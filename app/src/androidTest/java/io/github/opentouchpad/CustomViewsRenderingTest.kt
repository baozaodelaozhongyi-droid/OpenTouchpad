package io.github.opentouchpad

import android.animation.ValueAnimator
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.opentouchpad.service.AnchorPinView
import io.github.opentouchpad.service.BallBackgroundView
import io.github.opentouchpad.service.fitBallSwipeScale
import io.github.opentouchpad.service.TwoFingerGuideView
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Offscreen Canvas rendering regression suite covering OpenTouchpad's custom-drawn
 * Views and Drawables across both Material You and Liquid Glass modes, custom wallpapers,
 * zero-overdraw transparency, cursor supersampling, spark rings, and panel deformation.
 */
@RunWith(AndroidJUnit4::class)
class CustomViewsRenderingTest {

    private val instrumentation
        get() = InstrumentationRegistry.getInstrumentation()

    private val targetContext
        get() = instrumentation.targetContext

    private fun layoutView(view: View, width: Int, height: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        view.measure(wSpec, hSpec)
        view.layout(0, 0, width, height)
    }

    private fun hasVisiblePixel(bitmap: Bitmap, step: Int = 2): Boolean {
        for (y in 0 until bitmap.height step step) {
            for (x in 0 until bitmap.width step step) {
                if (Color.alpha(bitmap.getPixel(x, y)) > 0) return true
            }
        }
        return false
    }

    @Test
    fun ballChargeDrawsClockwiseInsideHaloAndClearsOnReset() {
        instrumentation.runOnMainSync {
            val view = BallBackgroundView(targetContext)
            layoutView(view, 120, 120)
            val bitmap = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            try {
                view.setCharge(0.5f, 0L, 0L)
                view.draw(canvas)
                assertTrue(Color.alpha(bitmap.getPixel(116, 60)) > 200)
                assertEquals(Color.TRANSPARENT, bitmap.getPixel(4, 60))
                assertEquals(Color.TRANSPARENT, bitmap.getPixel(60, 60))

                view.setCharge(1f, 0L, 0L)
                view.draw(canvas)
                assertTrue(Color.alpha(bitmap.getPixel(4, 60)) > 200)
                view.setCharge(0f, 0L, 0L)
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun fullDownSwipeRingLeavesBothTipsVisibleInsideWindow() {
        instrumentation.runOnMainSync {
            val frame = 120
            val disc = 103
            val center = (frame - disc) / 2 + disc / 2f
            val view = BallBackgroundView(targetContext)
            layoutView(view, disc, disc)
            val bitmap = Bitmap.createBitmap(frame, frame, Bitmap.Config.ARGB_8888)
            try {
                val deformation = FloatArray(5)
                computeBallDeformationInto(deformation, 0f, 240f, frame * 0.45f)
                view.setCharge(1f, 0L, 0L)
                val canvas = Canvas(bitmap)
                canvas.translate(center, center)
                canvas.rotate(deformation[2])
                canvas.scale(
                    fitBallSwipeScale(deformation[0] * 1.08f, frame, disc),
                    fitBallSwipeScale(deformation[1] * 1.08f, frame, disc),
                )
                canvas.translate(-disc / 2f, -disc / 2f)
                view.draw(canvas)
                assertTrue(Color.alpha(bitmap.getPixel(59, 5)) > 200)
                assertTrue(Color.alpha(bitmap.getPixel(59, 114)) > 200)
                for (x in 0 until frame) {
                    assertEquals(Color.TRANSPARENT, bitmap.getPixel(x, 0))
                    assertEquals(Color.TRANSPARENT, bitmap.getPixel(x, frame - 1))
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun touchpadSurfaceViewRendersMaterialGlassCustomBgAndZeroOverdraw() {
        instrumentation.runOnMainSync {
            val view = TouchpadSurfaceView(targetContext).apply {
                cornerRadiusPx = 28f
                baseColor = 0xFF2A2A28.toInt()
                strokeColor = 0x44FAF9F5
                glassTintColor = 0xFF3E4A59.toInt()
                isDarkTheme = true
                opacityPercent = 100
                pageCount = 3
                activePage = 1
                pageIndicatorColor = Color.WHITE
            }
            layoutView(view, 320, 220)

            val bitmap = Bitmap.createBitmap(320, 220, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val customBg = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.MAGENTA)
            }
            try {
                // 1. Opaque Material You mode
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertTrue("Material opaque surface must render center pixel", Color.alpha(bitmap.getPixel(160, 110)) > 200)

                // 2. Liquid Glass mode with interactive 3D tilt highlight
                view.isDarkTheme = false
                view.opacityPercent = 40
                view.setTilt(0.6f, -0.4f, 0.8f)
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertTrue("Liquid glass surface must render visible pixels", hasVisiblePixel(bitmap))

                // 3. Custom background bitmap with focus positioning
                view.opacityPercent = 95
                view.customBackgroundBitmap = customBg
                view.bgFocusXPercent = 25
                view.bgFocusYPercent = 75
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                val centerPx = bitmap.getPixel(160, 110)
                assertTrue(
                    "Custom magenta background should tint center pixel (got 0x${Integer.toHexString(centerPx)})",
                    Color.alpha(centerPx) > 180 && Color.red(centerPx) > 150 && Color.blue(centerPx) > 150,
                )

                // 4. 0% opacity zero-overdraw contract
                view.customBackgroundBitmap = null
                view.opacityPercent = 0
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertFalse("0% opacity surface must skip all Canvas overdraw", hasVisiblePixel(bitmap, step = 1))

                // 5. Degenerate 0x0 layout safety
                view.opacityPercent = 80
                layoutView(view, 0, 0)
                view.draw(canvas)
            } finally {
                view.customBackgroundBitmap = null
                customBg.recycle()
                bitmap.recycle()
            }
        }
    }

    @Test
    fun cursorArrowViewRendersDarkLightAndDynamicsWithoutCrash() {
        instrumentation.runOnMainSync {
            val view = CursorArrowView(targetContext)
            layoutView(view, 96, 96)

            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            try {
                // Dark pointer
                view.pointerColor = 0xFF141413.toInt()
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertTrue("Dark CursorArrowView must render visible arrow pixels", hasVisiblePixel(bitmap, step = 1))

                view.pointerColor = CURSOR_SPLIT_WHITE
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertTrue("Upper wing should show the background", Color.alpha(bitmap.getPixel(42, 31)) < 64)
                val wing = bitmap.getPixel(26, 44)
                assertTrue("Lower wing should be white", Color.alpha(wing) > 200 && Color.red(wing) > 245)

                // Light pointer + full dynamics exercise
                view.pointerColor = 0xFFF5F5F0.toInt()
                val nowNs = SystemClock.elapsedRealtimeNanos()
                view.onPadTouchDown(nowNs, 600L)
                view.onPadMovedPastSlop()
                view.onCursorMotion(vxDpPerSec = 420f, edgePushX = 0.5f, edgePushY = 0.25f, eventTimeNs = nowNs + 16_000_000L)
                view.setDragArmed(true, triggerPop = true)
                view.triggerClickPeck()
                view.triggerBlockedShake()

                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertTrue("Light CursorArrowView with dynamics must render visible pixels", hasVisiblePixel(bitmap, step = 1))

                view.setDragArmed(false)
                view.onPadTouchUp()
                view.resetDynamics()
                view.releaseCachedBitmap()
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun twoFingerTrailsStaySeparateAndShorterFramesClearOldSegments() {
        instrumentation.runOnMainSync {
            val guide = TwoFingerGuideView(targetContext).apply { applyTheme(Color.MAGENTA, false) }
            layoutView(guide, 300, 300)
            val bitmap = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                val left = List(101) { TrailPoint(50f, 40f + 2f * it) }
                val right = List(101) { TrailPoint(250f, 40f + 2f * it) }
                guide.frame = TwoFingerFrame(left, right)
                guide.draw(canvas)
                assertTrue(Color.alpha(bitmap.getPixel(50, 140)) > 0)
                assertTrue(Color.alpha(bitmap.getPixel(250, 140)) > 0)
                assertEquals(0, bitmap.getPixel(150, 140))

                bitmap.eraseColor(Color.TRANSPARENT)
                guide.frame = TwoFingerFrame(left.takeLast(2), right.takeLast(2))
                guide.draw(canvas)
                assertEquals(0, bitmap.getPixel(50, 140))
                assertEquals(0, bitmap.getPixel(250, 140))
                assertTrue(Color.alpha(bitmap.getPixel(50, 239)) > 0)

                // Exercise label reuse, mode changes and clearing before a held pan.
                for (angle in listOf(20f, 20.2f, -20f)) {
                    guide.frame = TwoFingerFrame(left, right, degrees = angle)
                    guide.draw(canvas)
                }
                for (scale in listOf(0.95f, 1.05f, 1.051f)) {
                    guide.frame = TwoFingerFrame(left, right, scale = scale)
                    guide.draw(canvas)
                }

                // Without a cursor the hands-only layer must be completely transparent,
                // including the previous trail and the connector between the tips.
                for (anchored in listOf(false, true)) {
                    bitmap.eraseColor(Color.TRANSPARENT)
                    guide.frame = TwoFingerFrame(left, right, anchored = anchored, handsOnly = true)
                    guide.draw(canvas)
                    assertFalse(hasVisiblePixel(bitmap, step = 1))
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun extendedHandsShareHotspotRasterAndYieldToSymmetricPreviews() {
        instrumentation.runOnMainSync {
            val cursor = CursorArrowView(targetContext).apply { dynamicsEnabled = false }
            cursor.handOpacityPercent = 0
            val size = cursor.fitCursor(300, 120, 120)
            layoutView(cursor, size, size)
            val h = cursor.windowHotspotPx
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            fun pixels(): IntArray {
                val out = IntArray(size * size)
                bitmap.getPixels(out, 0, size, 0, 0, size, size)
                bitmap.eraseColor(Color.TRANSPARENT)
                return out
            }
            try {
                for (color in listOf(Color.WHITE, Color.BLACK)) {
                    cursor.pointerColor = color
                    cursor.twoFingerState = TwoFingerState.DEFAULT
                    cursor.draw(canvas)
                    val pair = pixels()
                    assertEquals(h, cursor.windowHotspotPx)
                    assertTrue(pair.any { Color.alpha(it) > 128 })
                    for (state in listOf(TwoFingerState.ZOOM, TwoFingerState.ROTATE)) {
                        cursor.twoFingerState = state
                        cursor.draw(canvas)
                        assertTrue(pair.contentEquals(pixels()))
                    }
                    cursor.twoFingerState = TwoFingerState.ANCHOR
                    cursor.draw(canvas)
                    val finger = pixels()
                    assertFalse(pair.contentEquals(finger))
                    assertEquals(h, cursor.windowHotspotPx)
                    assertTrue(Color.alpha(finger[h * size + h]) > 0)
                    val pin = AnchorPinView(targetContext).apply { source = cursor }
                    layoutView(pin, size, size)
                    pin.draw(canvas)
                    assertTrue(finger.contentEquals(pixels()))
                    cursor.previewOccluded = true
                    cursor.draw(canvas)
                    assertTrue(pixels().all { it == 0 })
                    cursor.previewOccluded = false
                    val overlay = TwoFingerGuideView(targetContext)
                    overlay.applyTheme(Color.MAGENTA, color == Color.WHITE)
                    overlay.source = cursor
                    layoutView(overlay, size, size)
                    val first = listOf(TrailPoint(74f, 134f))
                    val second = listOf(TrailPoint(228f, 134f))
                    overlay.frame = TwoFingerFrame(first, second, handsOnly = true)
                    overlay.draw(canvas)
                    val pan = pixels()
                    cursor.drawContactHand(canvas, first.single())
                    cursor.drawContactHand(canvas, second.single())
                    assertTrue(pan.any { Color.alpha(it) > 128 })
                    assertTrue("Pan must draw exactly the two hands", pan.contentEquals(pixels()))
                    for (frame in listOf(
                        TwoFingerFrame(first, second, anchored = true, pinOnly = true),
                        TwoFingerFrame(first, second, anchored = true),
                        TwoFingerFrame(first, second),
                        TwoFingerFrame(first, second, scale = 1.8f),
                        TwoFingerFrame(first, second, degrees = 0f),
                        TwoFingerFrame(first, second, degrees = 45f),
                        TwoFingerFrame(first, second, degrees = -90f),
                    )) {
                        overlay.frame = frame
                        overlay.draw(canvas)
                        val guide = pixels()
                        if (frame.pinOnly) {
                            assertTrue(guide.all { it == 0 })
                        } else {
                            assertTrue(guide.any { Color.alpha(it) > 128 })
                            // The anchored guide contains only a horizontal dashed line.
                            val offAxis = guide.indices.any { i ->
                                kotlin.math.abs(i / size - 134) > 4 * targetContext.resources.displayMetrics.density &&
                                    Color.alpha(guide[i]) > 0
                            }
                            assertEquals(!frame.anchored, offAxis)
                            if (!frame.anchored) {
                                // Compare the palm and wrist against the actual pinned hand.
                                for (x in listOf(74, 228)) {
                                    for (dy in 48..88) for (dx in -12..32) {
                                        val expected = finger[(h + dy) * size + h + dx]
                                        if (Color.alpha(expected) == 255) {
                                            assertEquals(expected, guide[(134 + dy) * size + x + dx])
                                        }
                                    }
                                    assertTrue(Color.alpha(guide[(134 + 58) * size + x]) > 128)
                                }
                            }
                        }
                    }
                }
                cursor.twoFingerState = null
                assertEquals(h, cursor.windowHotspotPx)
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun largeDualHandsKeepTheirFullConfiguredSizeAndClearTheWindowBorder() {
        instrumentation.runOnMainSync {
            val cursor = CursorArrowView(targetContext).apply { dynamicsEnabled = false }
            for (requested in listOf(60, 120, 240, 480, 640)) {
                val side = cursor.fitCursor(24, 16, requested)
                layoutView(cursor, side, side)
                val h = cursor.windowHotspotPx
                val image = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
                try {
                    for (state in listOf(TwoFingerState.DEFAULT, TwoFingerState.ANCHOR)) {
                        image.eraseColor(Color.TRANSPARENT)
                        cursor.twoFingerState = state
                        cursor.draw(Canvas(image))
                        assertTransparentBorder(image)
                        assertEquals(requested, cursor.twoFingerHandSizePx)
                        assertTrue(Color.alpha(image.getPixel(h, h + requested * 2 / 3)) > 128)
                        assertEquals(0, Color.alpha(image.getPixel(h, h + requested * 9 / 10)))
                    }
                } finally {
                    image.recycle()
                }
            }
        }
    }

    private fun assertTransparentBorder(bitmap: Bitmap) {
        for (i in 0 until bitmap.width) {
            assertEquals(0, Color.alpha(bitmap.getPixel(i, 0)))
            assertEquals(0, Color.alpha(bitmap.getPixel(i, bitmap.height - 1)))
        }
        for (i in 0 until bitmap.height) {
            assertEquals(0, Color.alpha(bitmap.getPixel(0, i)))
            assertEquals(0, Color.alpha(bitmap.getPixel(bitmap.width - 1, i)))
        }
    }

    @Test
    fun longPressAndDragLockUseTheSameClosedHandAndRestoreTheExactArrow() {
        instrumentation.runOnMainSync {
            val context = targetContext.createConfigurationContext(Configuration().apply { densityDpi = 480 })
            val cursor = CursorArrowView(context).apply { dynamicsEnabled = false }
            val size = cursor.fitArrow(108)
            layoutView(cursor, size, size)
            val h = cursorWindowHotspotPx(size, cursor.windowInsetPx)
            val arrow = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val hand = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val actual = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            fun render(target: Bitmap) {
                target.eraseColor(Color.TRANSPARENT)
                cursor.draw(Canvas(target))
            }
            fun assertShape(expected: Bitmap) {
                render(actual)
                assertTrue(expected.sameAs(actual))
            }
            try {
                for (color in listOf(Color.BLACK, Color.WHITE)) {
                    cursor.pointerColor = color
                    render(arrow)
                    assertTrue(Color.alpha(arrow.getPixel(h + 55, h + 30)) > 200)
                    cursor.onPadTouchDown(1L, 500L)
                    cursor.onLongPressLatched()
                    render(hand)
                    assertTransparentBorder(hand)
                    // The old arrow's far wing must disappear completely.
                    assertEquals(0, Color.alpha(hand.getPixel(h + 55, h + 30)))
                    assertEquals(color, hand.getPixel(h, h))
                    for (offset in listOf(-24, 24)) {
                        assertTrue(Color.alpha(hand.getPixel(h + offset, h)) > 200)
                        assertTrue(Color.alpha(hand.getPixel(h, h + offset)) > 200)
                    }
                    // Scan across four knuckles, three interior creases and the outer rim.
                    for (x in listOf(-16, -1, 14, 27)) {
                        assertEquals(color, hand.getPixel(h + x, h - 19))
                    }
                    for (x in listOf(-26, -9, 7, 21, 35)) {
                        val ink = hand.getPixel(h + x, h - 19)
                        assertTrue(Color.alpha(ink) > 180)
                        assertTrue(if (color == Color.WHITE) Color.red(ink) < 90 else Color.red(ink) > 160)
                    }
                    cursor.dynamicsEnabled = true
                    cursor.dynamicsEnabled = false
                    assertShape(hand)
                    cursor.onPadTouchUp()
                    assertShape(arrow)

                    cursor.setDragArmed(true)
                    assertShape(hand)
                    cursor.onPadTouchDown(2L, 500L)
                    cursor.onPadTouchUp()
                    assertShape(hand)
                    cursor.setDragArmed(false)
                    assertShape(arrow)

                    // Stage 2 takes over from stage 1 without changing the image.
                    cursor.onLongPressLatched()
                    cursor.setDragArmed(true)
                    cursor.onPadTouchUp()
                    assertShape(hand)
                    cursor.visibility = View.GONE
                    cursor.releaseCachedBitmap()
                    cursor.visibility = View.VISIBLE
                    layoutView(cursor, size, size)
                    assertShape(hand)
                    cursor.setDragArmed(false)
                    assertShape(arrow)
                }
                cursor.pointerOpacityPercent = 40
                render(actual)
                assertTrue(Color.alpha(actual.getPixel(h + 55, h + 30)) in 99..104)
                cursor.setDragArmed(true)
                render(actual)
                assertEquals(255, Color.alpha(actual.getPixel(h, h)))
                cursor.handOpacityPercent = 60
                render(actual)
                assertTrue(Color.alpha(actual.getPixel(h, h)) in 150..156)
                cursor.handOpacityPercent = 0
                render(actual)
                assertFalse(hasVisiblePixel(actual, step = 1))
                cursor.setDragArmed(false)
                render(actual)
                assertTrue(Color.alpha(actual.getPixel(h + 55, h + 30)) in 99..104)
                cursor.handOpacityPercent = 100
                cursor.previewHandBriefly()
                assertShape(hand)
                cursor.clearHandPreview()
                render(actual)
                assertTrue(Color.alpha(actual.getPixel(h + 55, h + 30)) in 99..104)
                cursor.previewHandBriefly()
                cursor.onPadTouchDown(3L, 500L)
                render(actual)
                assertTrue(Color.alpha(actual.getPixel(h + 55, h + 30)) in 99..104)
            } finally {
                cursor.releaseCachedBitmap()
                arrow.recycle()
                hand.recycle()
                actual.recycle()
            }
        }
    }

    @Test
    fun independentHandSizeResizesGrabbingHandWithoutShiftingArrowOrHotspot() {
        instrumentation.runOnMainSync {
            val context = targetContext.createConfigurationContext(Configuration().apply { densityDpi = 480 })
            val view = CursorArrowView(context).apply {
                dynamicsEnabled = false
                pointerColor = Color.BLACK
            }
            // 1. Hand much larger than arrow (arrow 72px, hand 216px)
            val plainArrow = Bitmap.createBitmap(72, 72, Bitmap.Config.ARGB_8888)
            val bigSize = view.fitCursor(arrowSizePx = 72, handSizePx = 216)
            val bigSpec = computeCursorWindowSpec(72, 216, 3f)
            assertEquals(bigSpec.windowSizePx, bigSize)
            assertEquals(bigSpec.insetPx, view.windowInsetPx)
            assertEquals(bigSpec.hotspotPx, view.windowHotspotPx)
            val bigBmp = Bitmap.createBitmap(bigSize, bigSize, Bitmap.Config.ARGB_8888)

            // 2. Hand much smaller than arrow (arrow 144px, hand 48px)
            val smallSize = view.fitCursor(arrowSizePx = 144, handSizePx = 48)
            val smallSpec = computeCursorWindowSpec(144, 48, 3f)
            val smallBmp = Bitmap.createBitmap(smallSize, smallSize, Bitmap.Config.ARGB_8888)
            try {
                val standalone = CursorArrowView(context).apply {
                    dynamicsEnabled = false
                    pointerColor = Color.BLACK
                }
                layoutView(standalone, 72, 72)
                standalone.draw(Canvas(plainArrow))
                standalone.releaseCachedBitmap()

                assertEquals(bigSize, view.fitCursor(72, 216))
                layoutView(view, bigSize, bigSize)
                view.setDragArmed(false)
                view.draw(Canvas(bigBmp))
                for (y in 0 until 72 step 3) {
                    for (x in 0 until 72 step 3) {
                        assertEquals(plainArrow.getPixel(x, y), bigBmp.getPixel(bigSpec.insetPx + x, bigSpec.insetPx + y))
                    }
                }
                view.setDragArmed(true)
                bigBmp.eraseColor(Color.TRANSPARENT)
                view.draw(Canvas(bigBmp))
                assertTransparentBorder(bigBmp)
                val bigH = bigSpec.hotspotPx
                assertEquals(Color.BLACK, bigBmp.getPixel(bigH, bigH))
                assertTrue(Color.alpha(bigBmp.getPixel(bigH + 48, bigH)) > 200)
                assertTrue(Color.alpha(bigBmp.getPixel(bigH - 48, bigH)) > 200)

                assertEquals(smallSize, view.fitCursor(144, 48))
                layoutView(view, smallSize, smallSize)
                view.setDragArmed(true)
                smallBmp.eraseColor(Color.TRANSPARENT)
                view.draw(Canvas(smallBmp))
                assertTransparentBorder(smallBmp)
                val smallH = smallSpec.hotspotPx
                assertTrue(Color.alpha(smallBmp.getPixel(smallH, smallH)) > 200)
                assertEquals(0, Color.alpha(smallBmp.getPixel(smallH + 30, smallH)))
                assertEquals(0, Color.alpha(smallBmp.getPixel(smallH, smallH + 30)))
            } finally {
                view.releaseCachedBitmap()
                plainArrow.recycle()
                bigBmp.recycle()
                smallBmp.recycle()
            }
        }
    }

    @Test
    fun standaloneAndPaddedHandsFitWithoutChangingTheIdleArrow() {
        instrumentation.runOnMainSync {
            val context = targetContext.createConfigurationContext(Configuration().apply { densityDpi = 480 })
            for (arrow in listOf(24, 72, 95, 108, 480)) {
                val inset = cursorWindowInsetPx(arrow, 3f)
                val size = cursorWindowSizePx(arrow, inset)
                val view = CursorArrowView(context).apply {
                    dynamicsEnabled = false
                    pointerColor = Color.BLACK
                }
                val plain = Bitmap.createBitmap(arrow, arrow, Bitmap.Config.ARGB_8888)
                val padded = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                try {
                    layoutView(view, arrow, arrow)
                    view.setDragArmed(true)
                    view.draw(Canvas(plain))
                    val tip = cursorHotspotOffset(arrow.toFloat()).toInt()
                    assertTrue(Color.alpha(plain.getPixel(tip, tip)) > 100)
                    assertEquals(0, Color.alpha(plain.getPixel(arrow / 2, arrow / 2)))
                    if (arrow >= 72) {
                        assertTransparentBorder(plain)
                        assertTrue(Color.alpha(plain.getPixel(tip - 2, tip - 2)) > 150)
                    }
                    view.setDragArmed(false)
                    plain.eraseColor(Color.TRANSPARENT)
                    view.draw(Canvas(plain))
                    assertEquals(size, view.fitArrow(arrow))
                    layoutView(view, size, size)
                    view.draw(Canvas(padded))
                    for (y in 0 until arrow step 3) {
                        for (x in 0 until arrow step 3) {
                            assertEquals(plain.getPixel(x, y), padded.getPixel(inset + x, inset + y))
                        }
                    }
                    view.setDragArmed(true)
                    padded.eraseColor(Color.TRANSPARENT)
                    view.draw(Canvas(padded))
                    val h = cursorWindowHotspotPx(size, inset)
                    assertTransparentBorder(padded)
                    assertTrue(Color.alpha(padded.getPixel(h, h)) > 230)
                    val reach = arrow / 6
                    for (offset in listOf(-reach, reach)) {
                        assertTrue(Color.alpha(padded.getPixel(h + offset, h)) > 200)
                        assertTrue(Color.alpha(padded.getPixel(h, h + offset)) > 200)
                    }
                } finally {
                    view.releaseCachedBitmap()
                    plain.recycle()
                    padded.recycle()
                }
            }
        }
    }

    @Test
    fun staticGuideIsOnlyARoundEndedLineAndFadesAtTheSparkWindowEdge() {
        instrumentation.runOnMainSync {
            val context = targetContext.createConfigurationContext(Configuration().apply { densityDpi = 480 })
            val ring = TouchRingView(context).apply {
                maxRadius = 48f
                accent = Color.CYAN
            }
            val size = computeSparkWindowSizePx(48f, 2.6f * 3f, 3f)
            val h = size / 2
            assertEquals(136, h)
            layoutView(ring, size, size)
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            fun pixel(x: Int, y: Int) = bitmap.getPixel(h + x, h + y)
            fun render(dx: Int, dy: Int = 0) {
                ring.aimAt(dx.toFloat(), dy.toFloat())
                bitmap.eraseColor(Color.TRANSPARENT)
                ring.draw(canvas)
            }
            try {
                ring.pressUntilRelease()
                render(0)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
                render(1)
                assertEquals(Color.CYAN, pixel(0, 0))
                assertEquals(Color.CYAN, pixel(1, 0))
                render(0)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
                render(84) // 28 dp, well beyond the old 16 dp cutoff
                assertEquals(Color.CYAN, pixel(0, 0))
                assertEquals(Color.CYAN, pixel(42, 1))
                assertEquals(Color.CYAN, pixel(84, 0))
                val casing = pixel(42, 4)
                assertTrue(Color.alpha(casing) > 150 && Color.green(casing) < 80)
                // The casing reaches 4.8 px from the axis. No extra dot or ring.
                for (offset in 6..24) {
                    assertEquals(0, Color.alpha(pixel(0, offset)))
                    assertEquals(0, Color.alpha(pixel(0, -offset)))
                    assertEquals(0, Color.alpha(pixel(-offset, 0)))
                }
                render(-48, 64)
                assertEquals(Color.CYAN, pixel(-24, 32))
                render(106)
                assertTrue(Color.alpha(pixel(42, 0)) in 100..230)
                render(117)
                assertTrue(Color.alpha(pixel(42, 0)) in 1..50)
                render(121)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
                render(90, 90)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
                ring.accent = Color.MAGENTA
                render(0, -24)
                assertEquals(Color.MAGENTA, pixel(0, -18))
                ring.accent = Color.BLACK
                render(24)
                assertEquals(precisionMarkColor(Color.BLACK), pixel(12, 0))

                layoutView(ring, 40, 32)
                render(0)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
                render(4)
                assertTrue(Color.alpha(bitmap.getPixel(22, 16)) > 200)
                render(8)
                assertFalse(hasVisiblePixel(bitmap, step = 1))
                ring.release()
                assertTrue(ring.isIdle)
                assertEquals(View.GONE, ring.visibility)
            } finally {
                ring.clear()
                bitmap.recycle()
            }
        }
    }

    @Test
    fun touchRingViewDrawsTapHoldAndClearsToIdle() {
        instrumentation.runOnMainSync {
            var idleCallbacks = 0
            val view = TouchRingView(targetContext).apply {
                maxRadius = 70f
                strokeWidthPx = 6f
                accent = 0xFFC96442.toInt()
                onIdleListener = { idleCallbacks++ }
            }
            layoutView(view, 240, 240)

            val bitmap = Bitmap.createBitmap(240, 240, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            try {
                assertTrue("TouchRingView should start idle", view.isIdle)
                bitmap.eraseColor(Color.TRANSPARENT)
                view.draw(canvas)
                assertFalse("Idle TouchRingView should draw no pixels", hasVisiblePixel(bitmap))

                view.tap()
                if (ValueAnimator.areAnimatorsEnabled()) {
                    assertFalse("tap() should activate TouchRingView when animators are enabled", view.isIdle)
                    assertEquals(View.VISIBLE, view.visibility)
                    bitmap.eraseColor(Color.TRANSPARENT)
                    view.draw(canvas)
                    assertTrue("Active tap burst must draw visible pixels on first frame", hasVisiblePixel(bitmap))

                    view.press(600L)
                    view.offsetParticles(8f, -6f)
                    bitmap.eraseColor(Color.TRANSPARENT)
                    view.draw(canvas)
                    assertTrue("Active hold halo must draw visible pixels", hasVisiblePixel(bitmap))

                    view.release()
                    view.clear()
                    assertTrue("clear() must return TouchRingView to idle", view.isIdle)
                    assertEquals(View.GONE, view.visibility)
                    assertTrue("onIdleListener should fire when active TouchRingView clears", idleCallbacks >= 1)
                } else {
                    assertTrue("tap() should remain idle when system animators are disabled", view.isIdle)
                }
            } finally {
                view.clear()
                bitmap.recycle()
            }
        }
    }

    @Test
    fun bubbleDrawableAndMaskRenderCapsuleModesAndOutline() {
        instrumentation.runOnMainSync {
            val bitmap = Bitmap.createBitmap(180, 80, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            try {
                val bubble = BubbleDrawable(
                    baseColor = 0xFF334155.toInt(),
                    strokeColor = 0x55FFFFFF,
                    strokeWidthPx = 2f,
                    opacityPercent = 100,
                    dark = true,
                    glassTint = 0xFF475569.toInt(),
                    density = targetContext.resources.displayMetrics.density,
                )
                bubble.bounds = Rect(0, 0, 180, 80)

                // Material opaque capsule
                bitmap.eraseColor(Color.TRANSPARENT)
                bubble.draw(canvas)
                assertTrue("Capsule center should be opaque", Color.alpha(bitmap.getPixel(90, 40)) > 200)
                assertEquals("Outer corner outside capsule radius should remain transparent", 0, Color.alpha(bitmap.getPixel(0, 0)))

                val outline = Outline()
                bubble.getOutline(outline)
                assertFalse("BubbleDrawable must supply non-empty convex outline", outline.isEmpty)

                // Liquid Glass mode + interactive tilt
                bubble.updateStyle(
                    baseColor = 0xFFE2E8F0.toInt(),
                    strokeColor = 0x66FFFFFF,
                    strokeWidthPx = 3f,
                    opacityPercent = 40,
                    dark = false,
                    glassTint = 0xFF94A3B8.toInt(),
                    density = targetContext.resources.displayMetrics.density,
                )
                bubble.setInteractiveTilt(0.7f, -0.5f)
                bubble.alpha = 180
                bubble.colorFilter = PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_ATOP)
                bitmap.eraseColor(Color.TRANSPARENT)
                bubble.draw(canvas)
                assertTrue("Liquid Glass capsule should render visible center", Color.alpha(bitmap.getPixel(90, 40)) > 0)
                assertEquals("Liquid Glass outer corner should remain transparent", 0, Color.alpha(bitmap.getPixel(0, 0)))

                // Dark Liquid Glass + reset alpha/colorFilter + empty-bounds outline
                bubble.alpha = 255
                bubble.colorFilter = null
                bubble.updateStyle(
                    baseColor = 0xFF1E293B.toInt(),
                    strokeColor = 0x55FFFFFF,
                    strokeWidthPx = 2f,
                    opacityPercent = 45,
                    dark = true,
                    glassTint = 0xFF334155.toInt(),
                    density = targetContext.resources.displayMetrics.density,
                )
                bitmap.eraseColor(Color.TRANSPARENT)
                bubble.draw(canvas)
                assertTrue(hasVisiblePixel(bitmap))
                bubble.bounds = Rect(0, 0, 0, 0)
                bubble.getOutline(Outline())

                // BubbleMaskDrawable
                val mask = BubbleMaskDrawable()
                mask.bounds = Rect(0, 0, 180, 80)
                bitmap.eraseColor(Color.TRANSPARENT)
                mask.draw(canvas)
                assertEquals("BubbleMaskDrawable center must be opaque white", Color.WHITE, bitmap.getPixel(90, 40))
                assertEquals("BubbleMaskDrawable corner must stay transparent", 0, Color.alpha(bitmap.getPixel(0, 0)))
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun deformablePanelLayoutAppliesAndClearsDeformationCleanly() {
        instrumentation.runOnMainSync {
            val root = DeformablePanelLayout(targetContext)
            val surface = TouchpadSurfaceView(targetContext).apply {
                opacityPercent = 100
                baseColor = 0xFF262626.toInt()
            }
            val handle = View(targetContext).apply { setBackgroundColor(Color.CYAN) }
            val staticButton = View(targetContext).apply { setBackgroundColor(Color.YELLOW) }

            root.addView(surface, FrameLayout.LayoutParams(220, 160).apply { leftMargin = 40; topMargin = 40 })
            root.addView(handle, FrameLayout.LayoutParams(40, 40).apply { leftMargin = 0; topMargin = 0 })
            root.addView(staticButton, FrameLayout.LayoutParams(40, 40).apply { leftMargin = 260; topMargin = 0 })
            layoutView(root, 300, 240)

            val matrixValues = floatArrayOf(
                1.04f, 0.03f, 2f,
                -0.02f, 0.97f, 1f,
                0f, 0f, 1f,
            )
            root.setDeformationState(
                values = matrixValues,
                active = true,
                activeHandle = handle,
                springX = 12f,
                springY = -8f,
                grabProgress = 0.8f,
                handleCx = 20f,
                handleCy = 20f,
                maxChildLagPx = 10f,
            )

            assertEquals("Static button should receive temporary LAYER_TYPE_HARDWARE", View.LAYER_TYPE_HARDWARE, staticButton.layerType)
            assertEquals("TouchpadSurfaceView must stay LAYER_TYPE_NONE during deformation", View.LAYER_TYPE_NONE, surface.layerType)
            assertEquals("Active drag handle must stay LAYER_TYPE_NONE during deformation", View.LAYER_TYPE_NONE, handle.layerType)

            val bitmap = Bitmap.createBitmap(300, 240, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            try {
                root.draw(canvas)
                assertTrue("Deformed panel layout must draw visible pixels", hasVisiblePixel(bitmap))
            } finally {
                bitmap.recycle()
            }

            root.clearDeformation()
            assertEquals("clearDeformation must release static child hardware layer", View.LAYER_TYPE_NONE, staticButton.layerType)

            // Exercise setDeformationMatrix convenience overload (active = true -> false)
            root.setDeformationMatrix(matrixValues, active = true, activeHandle = handle)
            assertEquals(View.LAYER_TYPE_HARDWARE, staticButton.layerType)
            root.setDeformationMatrix(matrixValues, active = false, activeHandle = null)
            assertEquals(View.LAYER_TYPE_NONE, staticButton.layerType)
        }
    }

    @Test
    fun pressFeedbackButtonDownMoveOutBackInAndReleaseCoversFullLifecycle() {
        instrumentation.runOnMainSync {
            val host = FrameLayout(targetContext)
            val bubble = BubbleDrawable(
                baseColor = 0xFF334155.toInt(),
                strokeColor = 0x55FFFFFF,
                strokeWidthPx = 2f,
                opacityPercent = 60,
                dark = true,
                glassTint = 0xFF475569.toInt(),
                density = targetContext.resources.displayMetrics.density,
            )
            val button = View(targetContext).apply { background = bubble }
            host.addView(button, FrameLayout.LayoutParams(120, 80))
            layoutView(host, 200, 160)

            var enabled = true
            var haptics = 0
            PressFeedback.attach(
                view = button,
                isEnabled = { enabled },
                onHaptic = { haptics++ },
            )

            fun send(action: Int, x: Float, y: Float, down: Long, now: Long) {
                val ev = MotionEvent.obtain(down, now, action, x, y, 0)
                try {
                    button.dispatchTouchEvent(ev)
                } finally {
                    ev.recycle()
                }
            }

            val t0 = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN, 60f, 40f, t0, t0)
            assertEquals(1, haptics)
            send(MotionEvent.ACTION_MOVE, 90f, 50f, t0, t0 + 16L)
            // Drag outside 25% slop margin -> releases button press visual
            send(MotionEvent.ACTION_MOVE, 300f, 300f, t0, t0 + 32L)
            // Drag back inside -> re-applies downward impulse
            send(MotionEvent.ACTION_MOVE, 40f, 30f, t0, t0 + 48L)
            send(MotionEvent.ACTION_UP, 40f, 30f, t0, t0 + 64L)

            // Disabling feedback cancels active spring cleanly
            send(MotionEvent.ACTION_DOWN, 60f, 40f, t0 + 100L, t0 + 100L)
            enabled = false
            send(MotionEvent.ACTION_MOVE, 70f, 45f, t0 + 100L, t0 + 116L)
            PressFeedback.cancel(button)
            assertEquals(1f, button.scaleX, 0.001f)
            assertEquals(1f, button.scaleY, 0.001f)
            assertEquals(0f, button.rotationX, 0.001f)
            assertEquals(0f, button.rotationY, 0.001f)
        }
    }

    @Test
    fun themePaletteDynamicMonetAndWarmPalettesResolveAcrossDarkAndLight() {
        for (isDark in listOf(false, true)) {
            val dynamicAccent = resolveDynamicAccentColor(targetContext, isDark)
            assertTrue("Dynamic accent must be opaque", Color.alpha(dynamicAccent) == 0xFF)

            val dynTheme = resolveSettingsTheme(
                context = targetContext,
                isDark = isDark,
                isDynamic = true,
                customAccentColor = COLOR_DYNAMIC,
            )
            val customTheme = resolveSettingsTheme(
                context = targetContext,
                isDark = isDark,
                isDynamic = false,
                customAccentColor = 0xFF336699.toInt(),
            )
            assertTrue(Color.alpha(dynTheme.accentColor) == 0xFF)
            assertTrue(Color.alpha(customTheme.accentColor) == 0xFF)

            val monetPad = resolveTouchpadMaterialPalette(
                context = targetContext,
                customColor = COLOR_DYNAMIC,
                isDark = isDark,
                dynamicColor = true,
            )
            val customPad = resolveTouchpadMaterialPalette(
                context = targetContext,
                customColor = 0xFF336699.toInt(),
                isDark = isDark,
                dynamicColor = false,
            )
            assertTrue(monetPad.buttonBg != 0)
            assertTrue(customPad.buttonBg != 0)

            val monetRadial = resolveRadialMenuMaterialPalette(
                context = targetContext,
                customColor = COLOR_DYNAMIC,
                opacityPercent = 82,
                isDark = isDark,
                theme = dynTheme,
            )
            val customRadial = resolveRadialMenuMaterialPalette(
                context = targetContext,
                customColor = 0xFF336699.toInt(),
                opacityPercent = 82,
                isDark = isDark,
                theme = customTheme,
            )
            assertTrue(monetRadial.buttonNormalFill != 0)
            assertTrue(customRadial.buttonNormalFill != 0)
        }
    }

    @Test
    fun bubbleMaskConservePowerAndCursorPreviewPathsRenderCleanly() {
        val out = android.graphics.Outline()
        val maskOnly = BubbleMaskDrawable()
        maskOnly.setBounds(0, 0, 0, 0)
        maskOnly.getOutline(out)
        assertTrue(out.isEmpty)
        maskOnly.setBounds(0, 0, 120, 48)
        maskOnly.getOutline(out)
        assertFalse(out.isEmpty)
        maskOnly.setAlpha(128)
        maskOnly.setColorFilter(null)
        @Suppress("DEPRECATION")
        assertTrue(maskOnly.opacity == android.graphics.PixelFormat.TRANSLUCENT)
        val bmp = Bitmap.createBitmap(120, 48, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            maskOnly.draw(canvas)

            val maskBubble = BubbleDrawable(
                baseColor = Color.WHITE,
                isMask = true,
            )
            maskBubble.setBounds(0, 0, 120, 48)
            maskBubble.updateStyle(Color.RED, Color.BLUE, 2f, 60, true, Color.GREEN, 2f)
            maskBubble.setInteractiveTilt(0.5f, 0.5f)
            maskBubble.draw(canvas)
        } finally {
            bmp.recycle()
        }

        // Exercise conservePower & size-change & opacity setters on TouchpadSurfaceView and CursorArrowView
        instrumentation.runOnMainSync {
            val surface = TouchpadSurfaceView(targetContext).apply {
                conservePower = true
                conservePower = false
                conservePower = true
                opacityPercent = 45
            }
            surface.measure(
                View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(160, View.MeasureSpec.EXACTLY),
            )
            surface.layout(0, 0, 240, 160)
            val sBmp = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
            try {
                surface.draw(Canvas(sBmp))
                surface.layout(0, 0, 200, 140)
                surface.draw(Canvas(sBmp))
                // Exercise shortcut drawing border + live stroke overlay at both normal and 0% opacity.
                surface.shortcutStrokeColor = Color.MAGENTA
                surface.setShortcutArmed(true)
                surface.beginShortcutTrail(20f, 20f)
                surface.appendShortcutTrail(20f, 90f)
                surface.appendShortcutTrail(140f, 95f)
                surface.draw(Canvas(sBmp))
                surface.opacityPercent = 0
                surface.draw(Canvas(sBmp))
                surface.clearShortcutOverlay()
                surface.draw(Canvas(sBmp))
                assertEquals(View.LAYER_TYPE_NONE, surface.layerType)
            } finally {
                sBmp.recycle()
            }

            val cursor = CursorArrowView(targetContext).apply {
                conservePower = true
                conservePower = false
                pointerOpacityPercent = 70
                handOpacityPercent = 65
                previewHandBriefly(120L)
            }
            val size = cursor.fitArrow(48)
            cursor.measure(
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(size, View.MeasureSpec.EXACTLY),
            )
            cursor.layout(0, 0, size, size)
            val cBmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            try {
                cursor.draw(Canvas(cBmp))
                cursor.clearHandPreview()
                cursor.draw(Canvas(cBmp))
            } finally {
                cBmp.recycle()
            }

            val ring = TouchRingView(targetContext).apply {
                maxRadius = 40f
                strokeWidthPx = 4f
                accent = Color.CYAN
                conservePower = true
                conservePower = false
                conservePower = true
            }
            ring.measure(
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY),
            )
            ring.layout(0, 0, 120, 120)
            ring.tap()
            val rBmp = Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
            try {
                ring.draw(Canvas(rBmp))
            } finally {
                rBmp.recycle()
            }
            ring.clear()
        }
    }

    @Test
    fun snapTargetHighlightViewRendersHoverEdgeCaptureAndClickPulse() {
        instrumentation.runOnMainSync {
            val view = SnapTargetHighlightView(targetContext).apply {
                accent = Color.parseColor("#34D399")
                paddingPx = 12f
            }
            layoutView(view, 140, 140)
            val bmp = Bitmap.createBitmap(140, 140, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                // Hidden state draws nothing
                view.draw(canvas)
                assertFalse(hasVisiblePixel(bmp, step = 2))

                // Direct hover + click pulse
                view.showHighlight(isEdgeCapture = false)
                assertTrue(view.isShowingForTest)
                view.pulseClick()
                view.draw(canvas)
                assertTrue("Direct hover highlight should render visible pixels", hasVisiblePixel(bmp, step = 2))

                // Edge-capture mode + accent change
                bmp.eraseColor(Color.TRANSPARENT)
                view.accent = Color.parseColor("#60A5FA")
                view.showHighlight(isEdgeCapture = true)
                view.draw(canvas)
                assertTrue("Edge-capture highlight should render visible pixels", hasVisiblePixel(bmp, step = 2))

                // Hide & clear lifecycle
                view.hideHighlight(immediate = false)
                view.hideHighlight(immediate = true)
                assertFalse(view.isShowingForTest)
                view.clear()
            } finally {
                bmp.recycle()
            }
        }
    }

    @Test
    fun cursorArrowViewPreservesSupersampledBitmapsAcrossZOrderReattachFlag() {
        instrumentation.runOnMainSync {
            val view = CursorArrowView(targetContext)
            view.fitCursor(arrowSizePx = 64, handSizePx = 64)
            view.measure(
                View.MeasureSpec.makeMeasureSpec(128, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(128, View.MeasureSpec.EXACTLY),
            )
            view.layout(0, 0, 128, 128)
            val createdArrows = view.arrowBitmapCreateCountForTest
            val createdHands = view.handBitmapCreateCountForTest
            assertTrue("Expected supersampled arrow bitmap creation", createdArrows >= 1)
            assertTrue("Expected supersampled hand bitmap creation", createdHands >= 1)

            // Simulate raiseCursorAboveOverlays() reattach -> preserves cached bitmaps (0 extra allocations).
            view.preserveCacheAcrossNextDetach = true
            val onDetach = View::class.java.getDeclaredMethod("onDetachedFromWindow").apply { isAccessible = true }
            val onAttach = View::class.java.getDeclaredMethod("onAttachedToWindow").apply { isAccessible = true }
            onDetach.invoke(view)
            view.preserveCacheAcrossNextDetach = false
            onAttach.invoke(view)
            assertEquals("Z-order reattach must reuse arrow bitmap", createdArrows, view.arrowBitmapCreateCountForTest)
            assertEquals("Z-order reattach must reuse hand bitmap", createdHands, view.handBitmapCreateCountForTest)

            // Normal detach recycles and clears bitmaps; subsequent reattach rebuilds them.
            onDetach.invoke(view)
            onAttach.invoke(view)
            assertEquals(createdArrows + 1, view.arrowBitmapCreateCountForTest)
            assertEquals(createdHands + 1, view.handBitmapCreateCountForTest)
            view.releaseCachedBitmap()
        }
    }
}
