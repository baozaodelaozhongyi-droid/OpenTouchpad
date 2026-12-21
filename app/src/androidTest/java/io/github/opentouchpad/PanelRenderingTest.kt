package io.github.opentouchpad

import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.opentouchpad.service.PanelButtonRenderer
import io.github.opentouchpad.service.PanelButtonStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PanelRenderingTest {
    @Test
    fun sparseSlotsPreserveBackgroundAndDragHighlightDuringPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val renderer = PanelButtonRenderer()
            val buttons = listOf(PadAction.MOVE_PANEL, PadAction.NONE, PadAction.DRAG_LOCK)
            val slots = listOf(0, 2)
            val handle = ImageView(instrumentation.targetContext)
            val drag = ImageView(instrumentation.targetContext)
            val views = listOf(handle, drag)
            val palette = TouchpadPalette(
                Color.BLACK, Color.GRAY, Color.RED, Color.BLACK, Color.GRAY, Color.CYAN,
                handleText = Color.GREEN,
            )
            val active = PanelButtonStyle(palette, false, 80, Color.BLUE)
            val idle = PanelButtonStyle(palette, false, 80, null)
            val pad = ControlRect(0, 40, 120, 120)
            fun layout(width: Int) = ControlLayout(
                40, pad, listOf(ControlRect(0, 0, 40, 40), ControlRect(40, 0, 40, 40), ControlRect(80, 0, width, 40)),
            )

            renderer.layout(layout(40), views, slots, buttons, 1f, active)
            val params = drag.layoutParams as FrameLayout.LayoutParams
            val background = drag.background
            val highlight = drag.colorFilter
            val handleFilter = handle.colorFilter
            assertTrue(background is RippleDrawable)
            assertEquals(80, params.leftMargin)
            assertEquals(9, drag.paddingLeft)
            assertNotEquals(handleFilter, highlight)

            renderer.layout(layout(60), views, slots, buttons, 1f, null)
            assertSame(params, drag.layoutParams)
            assertEquals(60, params.width)
            assertEquals(19, drag.paddingLeft)
            assertSame(background, drag.background)
            assertSame(highlight, drag.colorFilter)

            renderer.refreshDragButtons(views, slots, buttons, 1f, idle)
            assertSame(background, drag.background)
            assertNotEquals(highlight, drag.colorFilter)
            assertSame(handleFilter, handle.colorFilter)
            renderer.layout(layout(60), views, slots, buttons, 1f, active)
            assertEquals(highlight, drag.colorFilter)
            assertSame(background, drag.background)
        }
    }

    @Test
    fun modeHighlightMovesBetweenDragAndTwoFingerSlots() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val renderer = PanelButtonRenderer()
            val actions = PadAction.entries.filter { it.isPadMode }
            assertEquals(
                listOf(PadAction.DRAG_LOCK, PadAction.TWO_FINGER_PAN, PadAction.TWO_FINGER_ZOOM,
                    PadAction.TWO_FINGER_ROTATE, PadAction.TWO_FINGER_ANCHOR),
                actions,
            )
            assertEquals(
                listOf(R.drawable.ic_lu_two_pan, R.drawable.ic_lu_two_zoom,
                    R.drawable.ic_lu_two_rotate, R.drawable.ic_lu_two_anchor),
                actions.drop(1).map { it.iconRes },
            )
            for (mode in actions) requireNotNull(instrumentation.targetContext.getDrawable(mode.iconRes))
            val views = actions.map { ImageView(instrumentation.targetContext).apply { layout(0, 0, 40, 40) } }
            val palette = TouchpadPalette(Color.BLACK, Color.GRAY, Color.RED, Color.BLACK, Color.GRAY, Color.CYAN)
            for (active in actions) {
                renderer.refreshDragButtons(
                    views, actions.indices.toList(), actions, 1f,
                    PanelButtonStyle(palette, false, 90, Color.BLUE, active),
                )
                val filter = views[actions.indexOf(active)].colorFilter
                assertEquals(1, views.count { it.colorFilter == filter })
            }
        }
    }

    @Test
    fun applyRectParamsPreservesPhysicalLeftMarginsUnderRtlLayoutDirection() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val ctx = instrumentation.targetContext
            val container = FrameLayout(ctx).apply {
                layoutDirection = View.LAYOUT_DIRECTION_RTL
            }
            val leftBtn = ImageView(ctx)
            val rightBtn = ImageView(ctx)
            val pad = View(ctx)
            container.addView(pad)
            container.addView(leftBtn)
            container.addView(rightBtn)

            val renderer = PanelButtonRenderer()
            renderer.applyRectParams(leftBtn, ControlRect(x = 12, y = 8, w = 48, h = 48))
            renderer.applyRectParams(rightBtn, ControlRect(x = 180, y = 8, w = 48, h = 48))
            renderer.applyRectParams(pad, ControlRect(x = 64, y = 60, w = 112, h = 100))

            val wSpec = View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY)
            container.measure(wSpec, hSpec)
            container.layout(0, 0, 240, 180)

            assertEquals("Left button must stay at physical x=12 under RTL", 12, leftBtn.left)
            assertEquals("Right button must stay at physical x=180 under RTL", 180, rightBtn.left)
            assertEquals("Touchpad surface must stay at physical x=64 under RTL", 64, pad.left)
            assertTrue("Buttons must not overlap under RTL", leftBtn.right <= rightBtn.left)
        }
    }
}
