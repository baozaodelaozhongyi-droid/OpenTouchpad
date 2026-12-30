package io.github.opentouchpad.settings

import io.github.opentouchpad.CUSTOM_DEFAULT_CONFIG
import io.github.opentouchpad.CUSTOM_EDGE_MAX_COUNT
import io.github.opentouchpad.CUSTOM_TEMPLATE_BALANCED
import io.github.opentouchpad.CUSTOM_TEMPLATE_BOTTOM_BAR
import io.github.opentouchpad.CUSTOM_TEMPLATE_RIGHT_L
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CornerOwner
import io.github.opentouchpad.CustomCorner
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.customDefaultPageButtons
import io.github.opentouchpad.defaultButtonsFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonSlotEditorStateTest {

    private val cell = 44
    private val gap = 6
    private val span = 4 * cell + 3 * gap
    private val totalW = 6 * cell + 5 * gap

    @Test
    fun edgeDividerHandleGeometryPositionsHorizontalAndVerticalHandles() {
        val hRect = computeEdgeDividerHandleRect(
            edge = CustomEdge.TOP,
            before = ControlRect(0, 0, 80, 44),
            after = ControlRect(86, 0, 80, 44),
            gap = gap,
            maxThicknessPx = 20,
            extraTouchPaddingPx = 14,
            minLengthPx = 24,
            insetPx = 4,
        )
        assertEquals(20, hRect.w)
        assertEquals(40, hRect.h)
        assertEquals(73, hRect.x)
        assertEquals(2, hRect.y)

        val vRect = computeEdgeDividerHandleRect(
            edge = CustomEdge.LEFT,
            before = ControlRect(0, 0, 44, 80),
            after = ControlRect(0, 86, 44, 80),
            gap = gap,
            maxThicknessPx = 20,
            extraTouchPaddingPx = 14,
            minLengthPx = 24,
            insetPx = 4,
        )
        assertEquals(40, vRect.w)
        assertEquals(20, vRect.h)
        assertEquals(2, vRect.x)
        assertEquals(73, vRect.y)
    }

    @Test
    fun cornerHandleGeometryCoversAllCornersAndOwners() {
        val totalH = 300
        val boxSize = 28
        for (corner in CustomCorner.entries) {
            for (owner in CornerOwner.entries) {
                val geom = computeCornerHandleGeometry(
                    corner = corner,
                    owner = owner,
                    cell = cell,
                    gap = gap,
                    totalW = totalW,
                    totalH = totalH,
                    boxSize = boxSize,
                    longBarPx = 14,
                    shortBarPx = 3,
                    openDotPx = 9,
                )
                assertEquals(boxSize, geom.boxRect.w)
                assertEquals(boxSize, geom.boxRect.h)
                when (owner) {
                    CornerOwner.HORIZONTAL -> {
                        assertEquals(14, geom.gripWidth)
                        assertEquals(3, geom.gripHeight)
                    }
                    CornerOwner.VERTICAL -> {
                        assertEquals(3, geom.gripWidth)
                        assertEquals(14, geom.gripHeight)
                    }
                    CornerOwner.OPEN -> {
                        assertEquals(9, geom.gripWidth)
                        assertEquals(9, geom.gripHeight)
                    }
                }
            }
        }
    }

    @Test
    fun templateMirrorAndEdgeCountMutationsPreserveGuardInvariants() {
        val cfg = CUSTOM_TEMPLATE_RIGHT_L.config
        val page0 = customDefaultPageButtons(cfg, page = 0, pageCount = 2)
        val page1 = customDefaultPageButtons(cfg, page = 1, pageCount = 2)

        // Apply template on page 0 unlocked
        val tplRes = computeTemplateApplication(
            template = CUSTOM_TEMPLATE_BOTTOM_BAR,
            page = 0,
            pageCount = 2,
            allPages = listOf(page0, page1),
            positionLocked = false,
        )
        assertEquals(CUSTOM_TEMPLATE_BOTTOM_BAR.config, tplRes.config)
        assertTrue(0 in tplRes.changedPages)

        // Apply template when position locked skips repair
        val lockedTpl = computeTemplateApplication(
            template = CUSTOM_TEMPLATE_BALANCED,
            page = 1,
            pageCount = 2,
            allPages = listOf(List(page0.size) { PadAction.HOME }, page1),
            positionLocked = true,
        )
        assertFalse(lockedTpl.repaired)

        // Mirror horizontally swaps left/right edge counts
        val mirrored = computeHorizontalMirrorMutation(cfg, page = 0, pageButtons = page0)
        assertEquals(cfg.rightCount, mirrored.config.leftCount)
        assertEquals(cfg.leftCount, mirrored.config.rightCount)
        assertFalse(mirrored.repaired)
        assertEquals(1, mirrored.changedPages.size)

        // Edge count mutation: unchanged & need-at-least-one-slot guards
        assertEquals(
            EdgeCountMutationResult.Unchanged,
            computeEdgeCountMutation(cfg, CustomEdge.TOP, cfg.topCount, 0, 1, listOf(page0), false),
        )
        val singleSlotCfg = CustomLayoutConfig(topCount = 1, bottomCount = 0, leftCount = 0, rightCount = 0)
        assertEquals(
            EdgeCountMutationResult.NeedAtLeastOneSlot,
            computeEdgeCountMutation(singleSlotCfg, CustomEdge.TOP, 0, 0, 1, listOf(listOf(PadAction.MOVE_PANEL)), false),
        )
        // Clamped out-of-bounds increase at max returns Unchanged
        val maxTopCfg = CustomLayoutConfig(topCount = CUSTOM_EDGE_MAX_COUNT, bottomCount = 1, leftCount = 0, rightCount = 0)
        assertEquals(
            EdgeCountMutationResult.Unchanged,
            computeEdgeCountMutation(maxTopCfg, CustomEdge.TOP, CUSTOM_EDGE_MAX_COUNT + 1, 0, 1, listOf(defaultButtonsFor(8)), false),
        )

        // Decrementing edge count repairs MOVE_PANEL if removed while unlocked
        val dropMoveCfg = CustomLayoutConfig(topCount = 2, bottomCount = 1, leftCount = 0, rightCount = 0)
        val dropMovePage = listOf(PadAction.HOME, PadAction.MOVE_PANEL, PadAction.BACK)
        val updated = computeEdgeCountMutation(
            oldConfig = dropMoveCfg,
            edge = CustomEdge.TOP,
            targetCount = 1,
            page = 0,
            pageCount = 1,
            allPages = listOf(dropMovePage),
            positionLocked = false,
        ) as EdgeCountMutationResult.Updated
        assertEquals(1, updated.mutation.config.topCount)
        assertTrue(updated.mutation.repaired)
        assertTrue(PadAction.MOVE_PANEL in updated.mutation.changedPages[0]!!)
    }

    @Test
    fun buttonSlotMapStateDrivesSelectionFineTuningDividersAndCorners() {
        val cfg = CUSTOM_DEFAULT_CONFIG
        val slots = customDefaultPageButtons(cfg, page = 0, pageCount = 1)
        val state = ButtonSlotMapState(
            isCustom = true,
            activeEditPage = 0,
            initialConfig = cfg,
            count = cfg.totalSlots,
            cell = cell,
            gap = gap,
            span = span,
            totalW = totalW,
            initialSlots = slots,
            initialSelection = 999, // out-of-range coerced to null
        )
        assertNull(state.activeSelection)
        assertNull(state.selectionUiState())

        // Selecting slot 0 changes selection from null -> 0
        assertEquals(true to null, state.trySelectSlot(0))
        assertEquals(0, state.activeSelection)
        // Re-tapping already selected slot signals action picker
        assertEquals(false to null, state.trySelectSlot(0))
        // Selecting slot 1 returns previous selection 0
        assertEquals(true to 0, state.trySelectSlot(1))

        val ui = state.selectionUiState()
        assertNotNull(ui)
        assertEquals(1, ui!!.slot)
        assertTrue(ui.canEqualize)

        // Updating slot action keeps slot list & rects synchronized
        state.updateSlotAction(1, PadAction.NONE)
        assertEquals(PadAction.NONE, state.slots[1])
        state.updateSlotAction(999, PadAction.HOME) // out-of-bounds ignored safely

        // Widen / narrow / equalize / divider step
        val widened = state.computeWidenedConfig(1)
        assertNotNull(widened)
        val heightChanged = state.applyFullCustomConfig(widened!!)
        assertFalse(heightChanged)
        assertEquals(widened, state.liveCfg)

        val equalized = state.computeEqualizedConfig(1)
        assertNotNull(equalized)
        state.applyFullCustomConfig(equalized!!)

        val narrowed = state.computeNarrowedConfig(0)
        assertNotNull(narrowed)
        assertNull(state.computeNarrowedConfig(999))
        assertNull(state.computeWidenedConfig(999))
        assertNull(state.computeEqualizedConfig(999))

        // Accessibility divider step & preview range
        val stepped = state.computeDividerStepConfig(CustomEdge.TOP, divIdx = 0, deltaPx = 16f)
        assertNotNull(stepped)
        val affectedRange = state.applyEdgePreviewConfig(CustomEdge.TOP, stepped!!)
        assertEquals(0 until state.liveCfg.topCount, affectedRange)
        assertEquals(stepped, state.liveCfg)

        // Corner ownership toggle, cycle, and drag resolution
        assertEquals(true to 1, state.trySelectSlot(0))
        val cornerUi = state.selectionUiState()!!
        val (corner, owned) = cornerUi.adjacentCornerOwnership.first()
        val toggled = state.toggleCornerOwnership(cornerUi.edge, corner, owned)
        assertNotNull(toggled)
        assertNotEquals(state.liveCfg.cornerOf(corner), toggled!!.cornerOf(corner))
        state.applyFullCustomConfig(toggled)

        val cycled = state.computeCornerCycleConfig(CustomCorner.TOP_LEFT)
        assertNotEquals(state.liveCfg.cornerOf(CustomCorner.TOP_LEFT), cycled.cornerOf(CustomCorner.TOP_LEFT))

        assertNull(state.computeCornerDragConfig(CustomCorner.TOP_LEFT, dx = 1f, dy = 1f, dragThreshold = 20f))
        val dragged = state.computeCornerDragConfig(CustomCorner.TOP_LEFT, dx = 60f, dy = 0f, dragThreshold = 12f)
            ?: state.computeCornerDragConfig(CustomCorner.TOP_LEFT, dx = 0f, dy = 60f, dragThreshold = 12f)
            ?: state.computeCornerDragConfig(CustomCorner.TOP_LEFT, dx = -60f, dy = 0f, dragThreshold = 12f)
        assertNotNull(dragged)

        // Applying a config with fewer tracks changes total height
        val tallerCfg = CustomLayoutConfig(topCount = 2, bottomCount = 2, leftCount = 5, rightCount = 5)
        assertTrue(state.applyFullCustomConfig(tallerCfg))
    }

    @Test
    fun presetModeStateNeverSelectsSlotsAndPadsShortSlotLists() {
        val state = ButtonSlotMapState(
            isCustom = false,
            activeEditPage = 0,
            initialConfig = CUSTOM_DEFAULT_CONFIG,
            count = 8,
            cell = cell,
            gap = gap,
            span = span,
            totalW = totalW,
            initialSlots = listOf(PadAction.MOVE_PANEL),
            initialSelection = 0,
        )
        assertNull(state.activeSelection)
        assertEquals(8, state.slots.size)
        assertEquals(PadAction.NONE, state.slots[7])
        assertEquals(false to null, state.trySelectSlot(0))
        assertNull(state.selectionUiState())
        state.updateSlotAction(1, PadAction.BACK)
        assertEquals(PadAction.BACK, state.slots[1])
    }
}
