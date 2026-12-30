package io.github.opentouchpad.settings

import io.github.opentouchpad.BUTTON_SLOT_CELLS
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CornerOwner
import io.github.opentouchpad.CustomCorner
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.CustomLayoutTemplate
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.adjacentCornersForSlot
import io.github.opentouchpad.canNarrowSlot
import io.github.opentouchpad.canWidenSlot
import io.github.opentouchpad.controlMinPadHeight
import io.github.opentouchpad.customDefaultPageButtons
import io.github.opentouchpad.customEdgeMinSizes
import io.github.opentouchpad.customEdgeRange
import io.github.opentouchpad.customMinPadHeight
import io.github.opentouchpad.dragEdgeDivider
import io.github.opentouchpad.edgeItemOffsetAndSize
import io.github.opentouchpad.equalizeEdgeWeights
import io.github.opentouchpad.layoutCustomRects
import io.github.opentouchpad.mirrorCustomLayoutHorizontally
import io.github.opentouchpad.nextCornerOwnerCycle
import io.github.opentouchpad.remapPagesForConfigChange
import io.github.opentouchpad.repairButtonPages
import io.github.opentouchpad.resolveCornerDragOwner
import io.github.opentouchpad.smartNarrowSlot
import io.github.opentouchpad.smartWidenSlot

/**
 * Pure-Kotlin geometry and editing state for the button slot map editor.
 * Keeps layout calculations, page mutations, selection state, and drag/a11y math free of Android dependencies.
 */
internal data class ButtonMapGeometry(
    val totalH: Int,
    val padRect: ControlRect,
    val slotRects: List<ControlRect>,
)

internal data class CornerHandleGeometry(
    val boxRect: ControlRect,
    val gripWidth: Int,
    val gripHeight: Int,
)

internal data class CustomPageMutationResult(
    val config: CustomLayoutConfig,
    val changedPages: Map<Int, List<PadAction>>,
    val repaired: Boolean,
)

internal sealed class EdgeCountMutationResult {
    object Unchanged : EdgeCountMutationResult()
    object NeedAtLeastOneSlot : EdgeCountMutationResult()
    data class Updated(val mutation: CustomPageMutationResult) : EdgeCountMutationResult()
}

internal data class CustomSlotSelectionState(
    val slot: Int,
    val edge: CustomEdge,
    val innerIdx: Int,
    val action: PadAction,
    val adjacentCornerOwnership: List<Pair<CustomCorner, Boolean>>,
    val canNarrow: Boolean,
    val canWiden: Boolean,
    val canEqualize: Boolean,
)

internal fun computeCustomMapHeight(cfg: CustomLayoutConfig, cell: Int, gap: Int): Int {
    val tracks = (if (cfg.countOf(CustomEdge.TOP) > 0) cell + gap else 0) +
        (if (cfg.countOf(CustomEdge.BOTTOM) > 0) cell + gap else 0)
    return tracks + customMinPadHeight(cell, gap, cfg)
}

internal fun computeInitialButtonMapLayout(
    isCustom: Boolean,
    liveCfg: CustomLayoutConfig,
    count: Int,
    cell: Int,
    gap: Int,
    span: Int,
    totalW: Int,
    slots: List<PadAction>,
): ButtonMapGeometry {
    if (isCustom) {
        val totalH = computeCustomMapHeight(liveCfg, cell, gap)
        val customLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, totalH, slots)
        return ButtonMapGeometry(totalH, customLayout.pad, customLayout.slots)
    }
    val padX = cell + gap
    val padY = cell + gap
    val padH = controlMinPadHeight(cell, gap, count)
    val totalH = 2 * cell + 2 * gap + padH
    val padRect = ControlRect(padX, padY, span, padH)
    val rects = if (count == 18) {
        val step = cell + gap
        BUTTON_SLOT_CELLS.map { (c, r) -> ControlRect(c * step, r * step, cell, cell) }
    } else {
        val edgeCount = count / 4
        val bottomY = padY + padH + gap
        val rightX = padX + span + gap
        buildList {
            for (i in 0 until edgeCount) {
                val (off, size) = edgeItemOffsetAndSize(i, span, edgeCount, gap)
                add(ControlRect(padX + off, 0, size, cell))
            }
            for (i in 0 until edgeCount) {
                val (off, size) = edgeItemOffsetAndSize(i, span, edgeCount, gap)
                add(ControlRect(padX + off, bottomY, size, cell))
            }
            for (i in 0 until edgeCount) {
                val (off, size) = edgeItemOffsetAndSize(i, padH, edgeCount, gap)
                add(ControlRect(0, padY + off, cell, size))
            }
            for (i in 0 until edgeCount) {
                val (off, size) = edgeItemOffsetAndSize(i, padH, edgeCount, gap)
                add(ControlRect(rightX, padY + off, cell, size))
            }
        }
    }
    return ButtonMapGeometry(totalH, padRect, rects)
}

internal fun computeEdgeDividerHandleRect(
    edge: CustomEdge,
    before: ControlRect,
    after: ControlRect,
    gap: Int,
    maxThicknessPx: Int,
    extraTouchPaddingPx: Int,
    minLengthPx: Int,
    insetPx: Int,
): ControlRect = if (edge.isHorizontal) {
    val cx = (before.x + before.w + after.x) / 2
    val hw = minOf(maxThicknessPx, gap + extraTouchPaddingPx)
    val hh = maxOf(minLengthPx, before.h - insetPx)
    ControlRect(cx - hw / 2, before.y + (before.h - hh) / 2, hw, hh)
} else {
    val cy = (before.y + before.h + after.y) / 2
    val hw = maxOf(minLengthPx, before.w - insetPx)
    val hh = minOf(maxThicknessPx, gap + extraTouchPaddingPx)
    ControlRect(before.x + (before.w - hw) / 2, cy - hh / 2, hw, hh)
}

internal fun computeCornerHandleGeometry(
    corner: CustomCorner,
    owner: CornerOwner,
    cell: Int,
    gap: Int,
    totalW: Int,
    totalH: Int,
    boxSize: Int,
    longBarPx: Int,
    shortBarPx: Int,
    openDotPx: Int,
): CornerHandleGeometry {
    val cx: Int
    val cy: Int
    val gw: Int
    val gh: Int
    when (owner) {
        CornerOwner.HORIZONTAL -> {
            cx = if (corner.horizontalOutSign < 0) cell / 2 else totalW - cell / 2
            cy = if (corner.verticalOutSign < 0) cell + gap / 2 else totalH - cell - gap / 2
            gw = longBarPx
            gh = shortBarPx
        }
        CornerOwner.VERTICAL -> {
            cx = if (corner.horizontalOutSign < 0) cell + gap / 2 else totalW - cell - gap / 2
            cy = if (corner.verticalOutSign < 0) cell / 2 else totalH - cell / 2
            gw = shortBarPx
            gh = longBarPx
        }
        CornerOwner.OPEN -> {
            cx = if (corner.horizontalOutSign < 0) cell / 2 else totalW - cell / 2
            cy = if (corner.verticalOutSign < 0) cell / 2 else totalH - cell / 2
            gw = openDotPx
            gh = openDotPx
        }
    }
    return CornerHandleGeometry(
        boxRect = ControlRect(cx - boxSize / 2, cy - boxSize / 2, boxSize, boxSize),
        gripWidth = gw,
        gripHeight = gh,
    )
}

internal fun computeTemplateApplication(
    template: CustomLayoutTemplate,
    page: Int,
    pageCount: Int,
    allPages: List<List<PadAction>>,
    positionLocked: Boolean,
): CustomPageMutationResult {
    val safeCount = pageCount.coerceAtLeast(1)
    val safePage = page.coerceIn(0, safeCount - 1)
    val tplButtons = customDefaultPageButtons(template.config, safePage, safeCount)
    val trialEnabled = List(safeCount) { i ->
        if (i == safePage) tplButtons else allPages.getOrElse(i) { emptyList() }
    }
    val repairedEnabled = if (positionLocked) {
        trialEnabled
    } else {
        repairButtonPages(trialEnabled, positionLocked = false)
    }
    val repaired = !positionLocked && repairedEnabled != trialEnabled
    val changes = repairedEnabled.indices
        .filter { it == safePage || repairedEnabled[it] != trialEnabled[it] }
        .associateWith { repairedEnabled[it] }
    return CustomPageMutationResult(template.config, changes, repaired)
}

internal fun computeHorizontalMirrorMutation(
    oldConfig: CustomLayoutConfig,
    page: Int,
    pageButtons: List<PadAction>,
): CustomPageMutationResult {
    val (mirroredCfg, mirroredPages) = mirrorCustomLayoutHorizontally(oldConfig, listOf(pageButtons))
    return CustomPageMutationResult(
        config = mirroredCfg,
        changedPages = mapOf(page to mirroredPages[0]),
        repaired = false,
    )
}

internal fun computeEdgeCountMutation(
    oldConfig: CustomLayoutConfig,
    edge: CustomEdge,
    targetCount: Int,
    page: Int,
    pageCount: Int,
    allPages: List<List<PadAction>>,
    positionLocked: Boolean,
): EdgeCountMutationResult {
    val normalizedOld = oldConfig.normalized()
    val cur = normalizedOld.countOf(edge)
    if (targetCount == cur) return EdgeCountMutationResult.Unchanged
    if (targetCount < cur && normalizedOld.totalSlots <= 1) {
        return EdgeCountMutationResult.NeedAtLeastOneSlot
    }
    val newCfg = normalizedOld.withCount(edge, targetCount)
    if (newCfg == normalizedOld) return EdgeCountMutationResult.Unchanged
    val safeCount = pageCount.coerceAtLeast(1)
    val safePage = page.coerceIn(0, safeCount - 1)
    val pageButtons = allPages.getOrElse(safePage) { emptyList() }
    val remappedPage = remapPagesForConfigChange(normalizedOld, newCfg, listOf(pageButtons))[0]
    val trialEnabled = List(safeCount) { i ->
        if (i == safePage) remappedPage else allPages.getOrElse(i) { emptyList() }
    }
    val repairedEnabled = repairButtonPages(trialEnabled, positionLocked)
    val repaired = !positionLocked && repairedEnabled != trialEnabled
    val changes = repairedEnabled.indices
        .filter { it == safePage || repairedEnabled[it] != trialEnabled[it] }
        .associateWith { repairedEnabled[it] }
    return EdgeCountMutationResult.Updated(CustomPageMutationResult(newCfg, changes, repaired))
}

/**
 * Pure-Kotlin state model for an active button slot map view, encapsulating live custom layout
 * geometry, selected slot, edge spans/min-sizes, and deterministic editing transitions.
 */
internal class ButtonSlotMapState(
    val isCustom: Boolean,
    val activeEditPage: Int,
    initialConfig: CustomLayoutConfig,
    val count: Int,
    val cell: Int,
    val gap: Int,
    val span: Int,
    val totalW: Int,
    initialSlots: List<PadAction>,
    initialSelection: Int?,
) {
    var liveCfg: CustomLayoutConfig = initialConfig.normalized()
        private set

    val slots: MutableList<PadAction> = MutableList(count) { i ->
        initialSlots.getOrElse(i) { PadAction.NONE }
    }

    var currentTotalH: Int
        private set

    var currentPadRect: ControlRect
        private set

    val slotRects: MutableList<ControlRect>

    var activeSelection: Int? = initialSelection?.takeIf { isCustom && it in slots.indices }
        private set

    init {
        val geom = computeInitialButtonMapLayout(isCustom, liveCfg, count, cell, gap, span, totalW, slots)
        currentTotalH = geom.totalH
        currentPadRect = geom.padRect
        slotRects = geom.slotRects.toMutableList()
    }

    /**
     * Selects [index] in custom mode if not already selected.
     * Returns the previous selection when selection changed, or `null` if the caller should open the action picker.
     */
    fun trySelectSlot(index: Int): Pair<Boolean, Int?> {
        if (!isCustom || index !in slots.indices || activeSelection == index) {
            return false to null
        }
        val prev = activeSelection
        activeSelection = index
        return true to prev
    }

    fun updateSlotAction(index: Int, picked: PadAction) {
        if (index !in slots.indices) return
        slots[index] = picked
        if (isCustom) {
            val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
            for (slot in slots.indices) {
                val rect = newLayout.slots.getOrNull(slot) ?: continue
                slotRects[slot] = rect
            }
        }
    }

    fun edgeTotalSpan(edge: CustomEdge, cfg: CustomLayoutConfig = liveCfg): Int {
        val (start, end) = customEdgeRange(edge, cfg, 0, totalW, 0, currentTotalH, cell, gap)
        return (end - start).coerceAtLeast(0)
    }

    fun edgeMinSizes(edge: CustomEdge, cfg: CustomLayoutConfig = liveCfg): List<Int> {
        val start = cfg.edgeStart(edge)
        val cnt = cfg.countOf(edge)
        val edgeActions = List(cnt) { i -> slots.getOrElse(start + i) { PadAction.NONE } }
        return customEdgeMinSizes(cell, cnt, edgeActions)
    }

    /** Applies a live divider drag preview for [edge] and returns the affected slot index range. */
    fun applyEdgePreviewConfig(edge: CustomEdge, updatedCfg: CustomLayoutConfig): IntRange {
        liveCfg = updatedCfg
        val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
        val start = liveCfg.edgeStart(edge)
        val cnt = liveCfg.countOf(edge)
        for (i in 0 until cnt) {
            val slot = start + i
            val rect = newLayout.slots.getOrNull(slot) ?: continue
            slotRects[slot] = rect
        }
        return start until (start + cnt)
    }

    /** Applies a full custom geometry change (weights/corners) and returns whether total map height changed. */
    fun applyFullCustomConfig(updatedCfg: CustomLayoutConfig): Boolean {
        liveCfg = updatedCfg.normalized()
        val newTotalH = computeCustomMapHeight(liveCfg, cell, gap)
        val heightChanged = newTotalH != currentTotalH
        currentTotalH = newTotalH
        val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
        currentPadRect = newLayout.pad
        for (slot in slots.indices) {
            val rect = newLayout.slots.getOrNull(slot) ?: continue
            slotRects[slot] = rect
        }
        return heightChanged
    }

    fun selectionUiState(): CustomSlotSelectionState? {
        val slot = activeSelection
        if (!isCustom || slot == null || slot !in slots.indices) return null
        val (edge, innerIdx) = liveCfg.locate(slot) ?: return null
        val desiredOwner = if (edge.isHorizontal) CornerOwner.HORIZONTAL else CornerOwner.VERTICAL
        val cornerOwnership = adjacentCornersForSlot(liveCfg, edge, innerIdx).map { corner ->
            corner to (liveCfg.cornerOf(corner) == desiredOwner)
        }
        val spanPx = edgeTotalSpan(edge, liveCfg)
        val mins = edgeMinSizes(edge, liveCfg)
        return CustomSlotSelectionState(
            slot = slot,
            edge = edge,
            innerIdx = innerIdx,
            action = slots[slot],
            adjacentCornerOwnership = cornerOwnership,
            canNarrow = canNarrowSlot(liveCfg, edge, innerIdx, spanPx, gap, mins),
            canWiden = canWidenSlot(liveCfg, edge, innerIdx, spanPx, gap, cell, mins),
            canEqualize = liveCfg.countOf(edge) >= 2,
        )
    }

    fun toggleCornerOwnership(edge: CustomEdge, corner: CustomCorner, currentlyOwned: Boolean): CustomLayoutConfig? {
        val desiredOwner = if (edge.isHorizontal) CornerOwner.HORIZONTAL else CornerOwner.VERTICAL
        val yieldOwner = if (edge.isHorizontal) CornerOwner.VERTICAL else CornerOwner.HORIZONTAL
        val nextOwner = if (currentlyOwned) yieldOwner else desiredOwner
        val nextCfg = liveCfg.withCorner(corner, nextOwner)
        return nextCfg.takeIf { it != liveCfg }
    }

    fun computeNarrowedConfig(slot: Int): CustomLayoutConfig? {
        val (edge, innerIdx) = liveCfg.locate(slot) ?: return null
        val nextCfg = smartNarrowSlot(
            cfg = liveCfg,
            edge = edge,
            innerIdx = innerIdx,
            edgeSpan = edgeTotalSpan(edge, liveCfg),
            gap = gap,
            edgeMinSizes = edgeMinSizes(edge, liveCfg),
        )
        return nextCfg.takeIf { it != liveCfg }
    }

    fun computeWidenedConfig(slot: Int): CustomLayoutConfig? {
        val (edge, innerIdx) = liveCfg.locate(slot) ?: return null
        val nextCfg = smartWidenSlot(
            cfg = liveCfg,
            edge = edge,
            innerIdx = innerIdx,
            edgeSpan = edgeTotalSpan(edge, liveCfg),
            gap = gap,
            buttonSize = cell,
            edgeMinSizes = edgeMinSizes(edge, liveCfg),
        )
        return nextCfg.takeIf { it != liveCfg }
    }

    fun computeEqualizedConfig(slot: Int): CustomLayoutConfig? {
        val (edge, _) = liveCfg.locate(slot) ?: return null
        val nextCfg = liveCfg.withWeights(edge, equalizeEdgeWeights(liveCfg.countOf(edge)))
        return nextCfg.takeIf { it != liveCfg }
    }

    fun computeDividerStepConfig(edge: CustomEdge, divIdx: Int, deltaPx: Float): CustomLayoutConfig? {
        val weights = dragEdgeDivider(
            liveCfg.weightsOf(edge),
            divIdx,
            deltaPx,
            edgeTotalSpan(edge, liveCfg),
            gap,
            edgeMinSizes(edge, liveCfg),
        )
        val next = liveCfg.withWeights(edge, weights)
        return next.takeIf { it != liveCfg }
    }

    fun computeCornerCycleConfig(corner: CustomCorner): CustomLayoutConfig =
        liveCfg.withCorner(corner, nextCornerOwnerCycle(liveCfg.cornerOf(corner)))

    fun computeCornerDragConfig(corner: CustomCorner, dx: Float, dy: Float, dragThreshold: Float): CustomLayoutConfig? {
        val curOwner = liveCfg.cornerOf(corner)
        val nextOwner = resolveCornerDragOwner(corner, curOwner, dx, dy, dragThreshold)
        return if (nextOwner != curOwner) liveCfg.withCorner(corner, nextOwner) else null
    }
}
