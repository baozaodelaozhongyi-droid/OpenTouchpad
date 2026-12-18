package io.github.opentouchpad.settings

import io.github.opentouchpad.ButtonLayoutMode
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CUSTOM_DEFAULT_CONFIG
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.defaultButtonsFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonMapGeometryTest {

    private fun rectsOverlap(a: ControlRect, b: ControlRect): Boolean =
        a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y

    @Test
    fun presetModesProduceNonOverlappingSlotsWithinBounds() {
        val cell = 44
        val gap = 4
        val span = 4 * cell + 3 * gap
        val totalW = 2 * cell + 2 * gap + span

        for (mode in ButtonLayoutMode.entries) {
            val slots = defaultButtonsFor(mode.count)
            val geom = computeInitialButtonMapLayout(
                isCustom = false,
                liveCfg = CUSTOM_DEFAULT_CONFIG,
                count = mode.count,
                cell = cell,
                gap = gap,
                span = span,
                totalW = totalW,
                slots = slots,
            )
            assertEquals("slot count for $mode", mode.count, geom.slotRects.size)
            assertTrue("positive height for $mode", geom.totalH > geom.padRect.h)
            assertTrue("pad width positive", geom.padRect.w > 0)
            assertTrue("pad height positive", geom.padRect.h > 0)

            for (i in geom.slotRects.indices) {
                val r = geom.slotRects[i]
                assertTrue("slot $i positive size in $mode", r.w > 0 && r.h > 0)
                assertTrue("slot $i inside width in $mode", r.x >= 0 && r.x + r.w <= totalW)
                assertTrue("slot $i inside height in $mode", r.y >= 0 && r.y + r.h <= geom.totalH)
                assertFalse("slot $i must not overlap pad in $mode", rectsOverlap(r, geom.padRect))
                for (j in i + 1 until geom.slotRects.size) {
                    assertFalse(
                        "slots $i and $j must not overlap in $mode",
                        rectsOverlap(r, geom.slotRects[j]),
                    )
                }
            }
        }
    }

    @Test
    fun customLayoutsRespectEdgeTracksAndZeroEdgeCases() {
        val cell = 44
        val gap = 4
        val span = 4 * cell + 3 * gap
        val totalW = 2 * cell + 2 * gap + span

        val configs = listOf(
            CUSTOM_DEFAULT_CONFIG,
            CustomLayoutConfig(topCount = 4, bottomCount = 0, leftCount = 0, rightCount = 0),
            CustomLayoutConfig(topCount = 0, bottomCount = 3, leftCount = 2, rightCount = 0),
            CustomLayoutConfig(topCount = 0, bottomCount = 0, leftCount = 3, rightCount = 3),
            CustomLayoutConfig(topCount = 5, bottomCount = 5, leftCount = 4, rightCount = 4),
        )
        for (cfg in configs) {
            val slots = List(cfg.totalSlots) { if (it == 0) PadAction.MOVE_PANEL else PadAction.BACK }
            val expectedH = computeCustomMapHeight(cfg, cell, gap)
            val geom = computeInitialButtonMapLayout(
                isCustom = true,
                liveCfg = cfg,
                count = 16,
                cell = cell,
                gap = gap,
                span = span,
                totalW = totalW,
                slots = slots,
            )
            assertEquals(expectedH, geom.totalH)
            assertEquals(cfg.totalSlots, geom.slotRects.size)
            assertTrue("pad stays positive", geom.padRect.w > 0 && geom.padRect.h > 0)
            if (cfg.countOf(CustomEdge.TOP) == 0) {
                assertEquals("no top track -> pad starts at y=0", 0, geom.padRect.y)
            }
            for (r in geom.slotRects) {
                assertFalse("custom slot must not overlap pad", rectsOverlap(r, geom.padRect))
            }
        }
    }
}
