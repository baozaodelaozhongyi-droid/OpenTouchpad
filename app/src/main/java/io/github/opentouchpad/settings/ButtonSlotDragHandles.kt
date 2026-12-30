package io.github.opentouchpad.settings

import android.graphics.Color
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CornerOwner
import io.github.opentouchpad.CustomCorner
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.dragEdgeDivider
import io.github.opentouchpad.service.ChoreographerFrameScheduler
import kotlin.math.hypot
import kotlin.math.roundToInt

internal fun applyFrameRect(v: View, r: ControlRect) {
    val lp = (v.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(r.w, r.h)
    lp.width = r.w
    lp.height = r.h
    lp.leftMargin = r.x
    lp.topMargin = r.y
    v.layoutParams = lp
}

/** 同边胶囊间拖拽调宽手柄（仅自定义模式）。 */
internal fun attachEdgeDividerHandles(
    scope: SettingsUiScope,
    map: FrameLayout,
    state: ButtonSlotMapState,
    onEdgeGeometryUpdated: (CustomEdge, CustomLayoutConfig) -> Unit,
    onDragFinished: (CustomLayoutConfig) -> Unit,
): (CustomEdge) -> Unit {
    val ctx = scope.context
    val theme = scope.theme
    val edgeDividers = HashMap<CustomEdge, MutableList<Triple<FrameLayout, View, Int>>>()

    var activeDrag: DividerDrag? = null
    val frames = ChoreographerFrameScheduler()
    lateinit var finishDrag: () -> Unit
    finishDrag = {
        scope.unregisterSliderFlusher(finishDrag)
        val current = activeDrag
        activeDrag = null
        current?.finish()
        Unit
    }
    map.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) = finishDrag()
    })

    fun repositionEdgeDividers(edge: CustomEdge) {
        val list = edgeDividers[edge] ?: return
        val start = state.liveCfg.edgeStart(edge)
        for ((handleBox, _, divIdx) in list) {
            val a = state.slotRects.getOrNull(start + divIdx) ?: continue
            val b = state.slotRects.getOrNull(start + divIdx + 1) ?: continue
            val rect = computeEdgeDividerHandleRect(
                edge = edge,
                before = a,
                after = b,
                gap = state.gap,
                maxThicknessPx = scope.dp(20),
                extraTouchPaddingPx = scope.dp(14),
                minLengthPx = scope.dp(24),
                insetPx = scope.dp(4),
            )
            applyFrameRect(handleBox, rect)
        }
    }

    CustomEdge.ALL.forEach { edge ->
        val cnt = state.liveCfg.countOf(edge)
        if (cnt < 2) return@forEach
        val list = ArrayList<Triple<FrameLayout, View, Int>>(cnt - 1)
        for (divIdx in 0 until cnt - 1) {
            val grip = View(ctx).apply {
                background = scope.roundedSurface(theme.tertiaryTextColor, 999)
                alpha = 0.7f
            }
            val gripLp = if (edge.isHorizontal) {
                FrameLayout.LayoutParams(scope.dp(3), scope.dp(14), Gravity.CENTER)
            } else {
                FrameLayout.LayoutParams(scope.dp(14), scope.dp(3), Gravity.CENTER)
            }
            val box = FrameLayout(ctx).apply {
                contentDescription = edgeDividerContentDescription(edge, divIdx, state.liveCfg, ctx)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                addView(grip, gripLp)
            }
            box.setAccessibilityDelegate(
                createEdgeDividerAccessibilityDelegate(
                    scope = scope,
                    state = state,
                    edge = edge,
                    divIdx = divIdx,
                    isDragActive = { activeDrag != null },
                    onEdgeGeometryUpdated = onEdgeGeometryUpdated,
                    onDragFinished = onDragFinished,
                ),
            )
            var startRaw = 0f
            var drag: DividerDrag? = null
            box.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (activeDrag != null) return@setOnTouchListener false
                        startRaw = if (edge.isHorizontal) ev.rawX else ev.rawY
                        val startCfg = state.liveCfg
                        val startWeights = startCfg.weightsOf(edge)
                        val spanPx = state.edgeTotalSpan(edge, startCfg)
                        val minSizes = state.edgeMinSizes(edge, startCfg)
                        drag = DividerDrag(frames, preview = { delta ->
                            val weights = dragEdgeDivider(startWeights, divIdx, delta, spanPx, state.gap, minSizes)
                            val next = startCfg.withWeights(edge, weights)
                            if (next != state.liveCfg) onEdgeGeometryUpdated(edge, next)
                        }, commit = { onDragFinished(startCfg) })
                        activeDrag = drag
                        scope.registerSliderFlusher(finishDrag)
                        v.parent?.requestDisallowInterceptTouchEvent(true)
                        grip.background = scope.roundedSurface(theme.accentColor, 999)
                        grip.alpha = 1f
                        scope.haptic(v)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val delta = (if (edge.isHorizontal) ev.rawX else ev.rawY) - startRaw
                        drag?.move(delta)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.parent?.requestDisallowInterceptTouchEvent(false)
                        grip.background = scope.roundedSurface(theme.tertiaryTextColor, 999)
                        grip.alpha = 0.7f
                        if (drag === activeDrag) finishDrag()
                        drag = null
                        true
                    }
                    else -> false
                }
            }
            map.addView(box)
            list.add(Triple(box, grip, divIdx))
        }
        edgeDividers[edge] = list
        repositionEdgeDividers(edge)
    }
    return ::repositionEdgeDividers
}

/** 跨角互挤手柄（仅自定义模式，且邻接横竖边均非空）。 */
internal fun attachCornerSeamHandles(
    scope: SettingsUiScope,
    map: FrameLayout,
    state: ButtonSlotMapState,
    onApplyFullGeometry: (CustomLayoutConfig) -> Unit,
): () -> Unit {
    val ctx = scope.context
    val theme = scope.theme
    val cornerHandles = HashMap<CustomCorner, Pair<FrameLayout, View>>(4)
    var draggingCorner: CustomCorner? = null

    fun styleCornerHandle(corner: CustomCorner, dragging: Boolean) {
        val (_, grip) = cornerHandles[corner] ?: return
        val owner = state.liveCfg.cornerOf(corner)
        if (dragging) {
            grip.background = scope.roundedSurface(theme.accentColor, 999)
            grip.alpha = 1f
        } else if (owner == CornerOwner.OPEN) {
            grip.background = scope.borderedSurface(Color.TRANSPARENT, theme.tertiaryTextColor, 999)
            grip.alpha = 0.85f
        } else {
            grip.background = scope.roundedSurface(theme.accentColor, 999)
            grip.alpha = 0.72f
        }
    }

    fun repositionCornerHandles() {
        val boxSize = maxOf(scope.dp(26), (state.cell * 0.64f).roundToInt())
        for ((corner, pair) in cornerHandles) {
            val (box, grip) = pair
            val owner = state.liveCfg.cornerOf(corner)
            box.contentDescription = cornerSeamContentDescription(corner, owner, ctx)
            val geom = computeCornerHandleGeometry(
                corner = corner,
                owner = owner,
                cell = state.cell,
                gap = state.gap,
                totalW = state.totalW,
                totalH = state.currentTotalH,
                boxSize = boxSize,
                longBarPx = scope.dp(14),
                shortBarPx = scope.dp(3),
                openDotPx = scope.dp(9),
            )
            applyFrameRect(box, geom.boxRect)
            val gLp = (grip.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(geom.gripWidth, geom.gripHeight, Gravity.CENTER)
            if (gLp.width != geom.gripWidth || gLp.height != geom.gripHeight) {
                gLp.width = geom.gripWidth
                gLp.height = geom.gripHeight
                gLp.gravity = Gravity.CENTER
                grip.layoutParams = gLp
            }
            styleCornerHandle(corner, draggingCorner == corner)
        }
    }

    val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    val dragThreshold = state.cell * 0.3f
    CustomCorner.entries.forEach { corner ->
        val cfg = state.liveCfg
        val hCnt = cfg.countOf(corner.horizontalEdge)
        val vCnt = cfg.countOf(corner.verticalEdge)
        if (hCnt <= 0 || vCnt <= 0) return@forEach
        val grip = View(ctx)
        val box = FrameLayout(ctx).apply {
            isFocusable = true
            setOnClickListener {
                onApplyFullGeometry(state.computeCornerCycleConfig(corner))
                scope.haptic(it)
            }
            addView(grip, FrameLayout.LayoutParams(scope.dp(14), scope.dp(3), Gravity.CENTER))
        }
        var startRawX = 0f
        var startRawY = 0f
        var dragged = false
        box.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    dragged = false
                    draggingCorner = corner
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    styleCornerHandle(corner, dragging = true)
                    scope.haptic(v)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - startRawX
                    val dy = ev.rawY - startRawY
                    if (!dragged && hypot(dx, dy) > touchSlop) {
                        dragged = true
                    }
                    val nextCfg = state.computeCornerDragConfig(corner, dx, dy, dragThreshold)
                    if (nextCfg != null) {
                        dragged = true
                        startRawX = ev.rawX
                        startRawY = ev.rawY
                        onApplyFullGeometry(nextCfg)
                        scope.haptic(v)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    draggingCorner = null
                    if (!dragged) {
                        v.performClick()
                    } else {
                        styleCornerHandle(corner, dragging = false)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    draggingCorner = null
                    styleCornerHandle(corner, dragging = false)
                    true
                }
                else -> false
            }
        }
        map.addView(box)
        cornerHandles[corner] = box to grip
    }
    repositionCornerHandles()
    return ::repositionCornerHandles
}
