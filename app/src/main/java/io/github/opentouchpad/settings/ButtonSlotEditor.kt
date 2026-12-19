package io.github.opentouchpad.settings

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.service.ChoreographerFrameScheduler
import io.github.opentouchpad.ActionPicker
import io.github.opentouchpad.BUTTON_PAGE_MAX
import io.github.opentouchpad.BUTTON_PAGE_MIN
import io.github.opentouchpad.BUTTON_SLOT_CELLS
import io.github.opentouchpad.ButtonLayoutMode
import io.github.opentouchpad.CUSTOM_EDGE_MAX_COUNT
import io.github.opentouchpad.CUSTOM_TEMPLATE_BALANCED
import io.github.opentouchpad.CUSTOM_TEMPLATE_BOTTOM_BAR
import io.github.opentouchpad.CUSTOM_TEMPLATE_RIGHT_L
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CornerOwner
import io.github.opentouchpad.CustomCorner
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.CustomLayoutTemplate
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.labelRes
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.PressFeedback
import io.github.opentouchpad.R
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
import io.github.opentouchpad.replacePageSlot
import io.github.opentouchpad.resolveCornerDragOwner
import io.github.opentouchpad.slotPositionDescription
import io.github.opentouchpad.smartNarrowSlot
import io.github.opentouchpad.smartWidenSlot
import io.github.opentouchpad.templateMatching
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 按钮布局与槽位编辑器窄宿主契约：与悬浮服务和 Activity 解耦。
 */
internal interface ButtonSlotEditorHost {
    fun previewButtonPage(page: Int, animate: Boolean = true)
    fun updatePanelGeometry()
}

internal fun buttonModeLabel(context: Context, count: Int): String = when (count) {
    4 -> context.getString(R.string.btn_mode_4)
    8 -> context.getString(R.string.btn_mode_8)
    12 -> context.getString(R.string.btn_mode_12)
    18 -> context.getString(R.string.btn_mode_18)
    else -> context.getString(R.string.btn_mode_16)
}

internal fun buttonModePillRes(count: Int): Int = when (count) {
    4 -> R.string.btn_mode_pill_4
    8 -> R.string.btn_mode_pill_8
    12 -> R.string.btn_mode_pill_12
    18 -> R.string.btn_mode_pill_18
    else -> R.string.btn_mode_pill_16
}

internal fun buttonSummaryText(context: Context, prefs: Prefs): String {
    val pages = prefs.buttonPageCount
    if (prefs.customLayoutEnabled) {
        val counts = prefs.activeCustomLayouts().map { it.totalSlots }.distinct()
        val base = if (counts.size == 1) {
            context.resources.getQuantityString(R.plurals.btn_mode_custom_short, counts[0], counts[0])
        } else {
            context.getString(R.string.btn_mode_pill_custom)
        }
        return if (pages > 1) context.getString(R.string.buttons_summary_pages_fmt, base, pages) else base
    }
    val base = if (pages > 1) {
        context.getString(buttonModePillRes(prefs.buttonCount))
    } else {
        buttonModeLabel(context, prefs.buttonCount)
    }
    return if (pages > 1) context.getString(R.string.buttons_summary_pages_fmt, base, pages) else base
}

internal fun buttonLayoutModeRow(
    scope: SettingsUiScope,
    getEditingPage: () -> Int,
    bindDescRefresh: ((() -> Unit) -> Unit)? = null,
    onModeChanged: () -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val theme = scope.theme
    val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, scope.dp(12), 0, scope.dp(8))
    }
    col.addView(titleText(scope, scope.getString(R.string.set_button_layout_mode)).apply {
        setPadding(scope.dp(16), 0, scope.dp(16), scope.dp(8))
    })

    val container = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
        background = scope.roundedSurface(theme.trackColor, 12)
    }
    val rows = listOf(
        listOf(
            ButtonLayoutMode.FOUR as ButtonLayoutMode? to R.string.btn_mode_pill_4,
            ButtonLayoutMode.EIGHT as ButtonLayoutMode? to R.string.btn_mode_pill_8,
            ButtonLayoutMode.TWELVE as ButtonLayoutMode? to R.string.btn_mode_pill_12,
        ),
        listOf(
            ButtonLayoutMode.SIXTEEN as ButtonLayoutMode? to R.string.btn_mode_pill_16,
            ButtonLayoutMode.EIGHTEEN as ButtonLayoutMode? to R.string.btn_mode_pill_18,
            null as ButtonLayoutMode? to R.string.btn_mode_pill_custom,
        ),
    )

    fun currentDescText(): String = if (prefs.customLayoutEnabled) {
        val editPage = getEditingPage().coerceIn(0, prefs.buttonPageCount - 1)
        val count = prefs.customLayoutForPage(editPage).totalSlots
        ctx.resources.getQuantityString(R.plurals.btn_mode_custom_desc, count, count)
    } else {
        val res = when (prefs.buttonCount) {
            4 -> R.string.btn_mode_4_desc
            8 -> R.string.btn_mode_8_desc
            12 -> R.string.btn_mode_12_desc
            18 -> R.string.btn_mode_18_desc
            else -> R.string.btn_mode_16_desc
        }
        scope.getString(res)
    }

    val optionViews = ArrayList<Pair<ButtonLayoutMode?, TextView>>(6)
    val descView = hintText(scope, currentDescText()).apply {
        setPadding(scope.dp(16), scope.dp(6), scope.dp(16), 0)
    }

    fun renderSelection() {
        val isCustom = prefs.customLayoutEnabled
        val count = prefs.buttonCount
        optionViews.forEach { (mode, tv) ->
            val selected = if (mode == null) isCustom else (!isCustom && count == mode.count)
            tv.typeface = if (selected) scope.sansMedium else Typeface.DEFAULT
            tv.setTextColor(if (selected) theme.textColor else theme.secondaryTextColor)
            tv.background = if (selected) {
                scope.roundedSurface(theme.elevatedColor, 9).apply { setStroke(maxOf(1, scope.dp(1)), theme.borderColor) }
            } else {
                scope.ripple(null, theme.rippleColor, 9)
            }
            tv.elevation = if (selected) scope.dp(1).toFloat() else 0f
        }
        descView.text = currentDescText()
    }
    bindDescRefresh?.invoke(::renderSelection)

    rows.forEachIndexed { rowIdx, items ->
        val rowLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        items.forEach { (mode, labelRes) ->
            val tv = TextView(ctx).apply {
                tag = if (mode == null) "btn_layout_custom" else "btn_layout_${mode.count}"
                text = scope.getString(labelRes)
                textSize = 13.5f
                gravity = Gravity.CENTER
                isClickable = true
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                contentDescription = scope.getString(labelRes)
                setOnClickListener {
                    scope.haptic(this)
                    if (mode == null) {
                        if (!prefs.customLayoutEnabled) {
                            prefs.customLayoutEnabled = true
                            renderSelection()
                            scope.reloadService()
                            onModeChanged()
                        }
                    } else {
                        if (prefs.customLayoutEnabled || prefs.buttonCount != mode.count) {
                            prefs.customLayoutEnabled = false
                            prefs.buttonCount = mode.count
                            renderSelection()
                            scope.reloadService()
                            onModeChanged()
                        }
                    }
                }
            }
            optionViews.add(mode to tv)
            rowLayout.addView(tv, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply {
                setMargins(scope.dp(2), 0, scope.dp(2), 0)
            })
        }
        container.addView(rowLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            if (rowIdx > 0) topMargin = scope.dp(4)
        })
    }
    renderSelection()

    col.addView(container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        setMargins(scope.dp(16), 0, scope.dp(16), 0)
    })
    col.addView(descView)

    return col
}

internal fun customLayoutEditorRow(
    scope: SettingsUiScope,
    host: ButtonSlotEditorHost,
    getEditingPage: () -> Int,
    bindRefresh: (() -> Unit) -> Unit,
    onLayoutChanged: (rebuildSlotMap: Boolean) -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val theme = scope.theme
    val col = LinearLayout(ctx).apply {
        tag = "custom_layout_editor"
        orientation = LinearLayout.VERTICAL
        setPadding(scope.dp(16), scope.dp(10), scope.dp(16), scope.dp(12))
    }

    // 1. 快捷模板 & 左右镜像
    col.addView(TextView(ctx).apply {
        text = scope.getString(R.string.custom_templates_label)
        textSize = 13f
        typeface = scope.sansMedium
        setTextColor(theme.secondaryTextColor)
        setPadding(0, 0, 0, scope.dp(6))
    })

    val tplMeta = listOf(
        CUSTOM_TEMPLATE_BALANCED to R.string.custom_tpl_balanced,
        CUSTOM_TEMPLATE_RIGHT_L to R.string.custom_tpl_right_l,
        CUSTOM_TEMPLATE_BOTTOM_BAR to R.string.custom_tpl_bottom_bar,
    )
    val tplViews = ArrayList<Pair<CustomLayoutTemplate, TextView>>(3)
    var refreshEditorUi: (() -> Unit)? = null

    fun currentEditPage(): Int = getEditingPage().coerceIn(0, prefs.buttonPageCount - 1)

    fun applyTemplate(tpl: CustomLayoutTemplate) {
        val pageCount = prefs.buttonPageCount
        val page = currentEditPage()
        val tplButtons = customDefaultPageButtons(tpl.config, page, pageCount)
        val allPages = prefs.allStoredButtonPages()
        val trialEnabled = List(pageCount) { i -> if (i == page) tplButtons else allPages[i] }
        val repairedEnabled = if (prefs.panelPositionLocked) {
            trialEnabled
        } else {
            repairButtonPages(trialEnabled, positionLocked = false)
        }
        if (!prefs.panelPositionLocked && repairedEnabled != trialEnabled) {
            scope.toast(scope.getString(R.string.button_page_repaired_toast))
        }
        val changes = repairedEnabled.indices.filter { it == page || repairedEnabled[it] != trialEnabled[it] }
        prefs.setCustomLayoutForPage(page, tpl.config, changes.associateWith { repairedEnabled[it] })
        scope.reloadService()
        if (page > 0) host.previewButtonPage(page, animate = false)
        refreshEditorUi?.invoke()
        onLayoutChanged(true)
    }

    fun makeActionChip(label: String, onClick: (View) -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        typeface = scope.sansMedium
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        setPadding(scope.dp(8), 0, scope.dp(8), 0)
        setOnClickListener {
            scope.haptic(it)
            onClick(it)
        }
    }

    val mirrorBtn = makeActionChip(scope.getString(R.string.custom_btn_mirror)) {
        val page = currentEditPage()
        val oldCfg = prefs.customLayoutForPage(page)
        val oldPageButtons = prefs.allStoredButtonPages()[page]
        val (mCfg, mPages) = mirrorCustomLayoutHorizontally(oldCfg, listOf(oldPageButtons))
        prefs.setCustomLayoutForPage(page, mCfg, mapOf(page to mPages[0]))
        scope.reloadService()
        if (page > 0) host.previewButtonPage(page, animate = false)
        refreshEditorUi?.invoke()
        onLayoutChanged(true)
    }.apply { tag = "custom_btn_mirror" }
    tplMeta.forEach { (tpl, labelRes) ->
        val tv = makeActionChip(scope.getString(labelRes)) { applyTemplate(tpl) }
        tplViews.add(tpl to tv)
    }

    val tplGrid = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val tplRow1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    val tplRow2 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    tplRow1.addView(tplViews[0].second, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply { marginEnd = scope.dp(6) })
    tplRow1.addView(tplViews[1].second, LinearLayout.LayoutParams(0, scope.dp(36), 1f))
    tplRow2.addView(tplViews[2].second, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply { marginEnd = scope.dp(6) })
    tplRow2.addView(mirrorBtn, LinearLayout.LayoutParams(0, scope.dp(36), 1f))
    tplGrid.addView(tplRow1)
    tplGrid.addView(tplRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = scope.dp(6)
    })
    col.addView(tplGrid)

    // 2. 四边键数微调（2x2 步进器）
    val edgeCountLabels = HashMap<CustomEdge, TextView>(4)
    val edgeMinusBtns = HashMap<CustomEdge, TextView>(4)
    val edgePlusBtns = HashMap<CustomEdge, TextView>(4)

    fun renderEditorState() {
        val cfg = prefs.customLayoutForPage(currentEditPage())
        val matched = templateMatching(cfg)
        tplViews.forEach { (tpl, tv) ->
            val selected = matched == tpl
            tv.setTextColor(if (selected) theme.accentColor else theme.textColor)
            tv.background = scope.ripple(
                if (selected) {
                    scope.borderedSurface(theme.accentSoftColor, theme.accentColor, 10)
                } else {
                    scope.borderedSurface(theme.trackColor, theme.borderColor, 10)
                },
                theme.rippleColor,
                10,
            )
        }
        mirrorBtn.setTextColor(theme.textColor)
        mirrorBtn.background = scope.ripple(scope.borderedSurface(theme.trackColor, theme.borderColor, 10), theme.rippleColor, 10)

        val total = cfg.totalSlots
        CustomEdge.ALL.forEach { edge ->
            val cnt = cfg.countOf(edge)
            edgeCountLabels[edge]?.text = scope.getString(R.string.custom_edge_count_fmt, cnt)
            val canDec = cnt > 0 && total > 1
            val canInc = cnt < CUSTOM_EDGE_MAX_COUNT
            edgeMinusBtns[edge]?.apply {
                alpha = if (canDec) 1f else 0.35f
                setTextColor(if (canDec) theme.textColor else theme.tertiaryTextColor)
            }
            edgePlusBtns[edge]?.apply {
                alpha = if (canInc) 1f else 0.35f
                setTextColor(if (canInc) theme.textColor else theme.tertiaryTextColor)
            }
        }
    }
    refreshEditorUi = ::renderEditorState
    bindRefresh(::renderEditorState)

    col.addView(TextView(ctx).apply {
        text = scope.getString(R.string.custom_edges_label)
        textSize = 13f
        typeface = scope.sansMedium
        setTextColor(theme.secondaryTextColor)
        setPadding(0, scope.dp(12), 0, scope.dp(6))
    })

    fun applyEdgeCount(edge: CustomEdge, target: Int) {
        val pageCount = prefs.buttonPageCount
        val page = currentEditPage()
        val oldCfg = prefs.customLayoutForPage(page)
        val cur = oldCfg.countOf(edge)
        if (target == cur) return
        if (target < cur && oldCfg.totalSlots <= 1) {
            scope.toast(scope.getString(R.string.custom_edge_need_one_toast))
            return
        }
        val newCfg = oldCfg.withCount(edge, target)
        val allPages = prefs.allStoredButtonPages()
        val remappedPage = remapPagesForConfigChange(oldCfg, newCfg, listOf(allPages[page]))[0]
        val trialEnabled = List(pageCount) { i -> if (i == page) remappedPage else allPages[i] }
        val repairedEnabled = repairButtonPages(trialEnabled, prefs.panelPositionLocked)
        if (!prefs.panelPositionLocked && repairedEnabled != trialEnabled) {
            scope.toast(scope.getString(R.string.button_page_repaired_toast))
        }
        val changes = repairedEnabled.indices.filter { it == page || repairedEnabled[it] != trialEnabled[it] }
        prefs.setCustomLayoutForPage(page, newCfg, changes.associateWith { repairedEnabled[it] })
        scope.reloadService()
        if (page > 0) host.previewButtonPage(page, animate = false)
        renderEditorState()
        onLayoutChanged(true)
    }

    fun buildStepper(edge: CustomEdge): View {
        val labelRes = edgeNameRes(edge)
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(scope.dp(10), scope.dp(4), scope.dp(6), scope.dp(4))
            background = scope.borderedSurface(theme.trackColor, theme.borderColor, 10)
        }
        box.addView(TextView(ctx).apply {
            text = scope.getString(labelRes)
            textSize = 13f
            typeface = scope.sansMedium
            setTextColor(theme.textColor)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun stepBtn(symbol: String, desc: String, onTap: () -> Unit): TextView = TextView(ctx).apply {
            text = symbol
            textSize = 16f
            typeface = scope.sansMedium
            gravity = Gravity.CENTER
            contentDescription = desc
            isClickable = true
            background = scope.ripple(scope.roundedSurface(theme.elevatedColor, 8), theme.rippleColor, 8)
            setOnClickListener {
                scope.haptic(it)
                onTap()
            }
        }
        val minus = stepBtn("−", "${scope.getString(labelRes)} -") {
            applyEdgeCount(edge, prefs.customLayoutForPage(currentEditPage()).countOf(edge) - 1)
        }.apply { tag = "custom_edge_${edge.name.lowercase()}_minus" }
        val valTv = TextView(ctx).apply {
            textSize = 14f
            typeface = scope.sansMedium
            gravity = Gravity.CENTER
            setTextColor(theme.textColor)
        }
        val plus = stepBtn("+", "${scope.getString(labelRes)} +") {
            applyEdgeCount(edge, prefs.customLayoutForPage(currentEditPage()).countOf(edge) + 1)
        }.apply { tag = "custom_edge_${edge.name.lowercase()}_plus" }
        edgeMinusBtns[edge] = minus
        edgeCountLabels[edge] = valTv
        edgePlusBtns[edge] = plus
        box.addView(minus, LinearLayout.LayoutParams(scope.dp(28), scope.dp(28)))
        box.addView(valTv, LinearLayout.LayoutParams(scope.dp(26), ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(plus, LinearLayout.LayoutParams(scope.dp(28), scope.dp(28)))
        return box
    }

    val stepRow1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    stepRow1.addView(buildStepper(CustomEdge.TOP), LinearLayout.LayoutParams(0, scope.dp(40), 1f).apply { marginEnd = scope.dp(6) })
    stepRow1.addView(buildStepper(CustomEdge.BOTTOM), LinearLayout.LayoutParams(0, scope.dp(40), 1f))
    val stepRow2 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    stepRow2.addView(buildStepper(CustomEdge.LEFT), LinearLayout.LayoutParams(0, scope.dp(40), 1f).apply { marginEnd = scope.dp(6) })
    stepRow2.addView(buildStepper(CustomEdge.RIGHT), LinearLayout.LayoutParams(0, scope.dp(40), 1f))
    col.addView(stepRow1)
    col.addView(stepRow2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = scope.dp(6)
    })

    renderEditorState()
    return col
}

internal fun buttonPagesControlRow(
    scope: SettingsUiScope,
    getEditingPage: () -> Int,
    setEditingPage: (Int) -> Unit,
    bindRefresh: (() -> Unit) -> Unit,
    onPageCountChanged: (Int) -> Unit,
    onEditingPageChanged: (Int) -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val theme = scope.theme
    val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(scope.dp(16), scope.dp(10), scope.dp(16), scope.dp(4))
    }
    col.addView(titleText(scope, scope.getString(R.string.set_button_page_count)).apply {
        setPadding(0, 0, 0, scope.dp(8))
    })

    val countTrack = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
        background = scope.roundedSurface(theme.trackColor, 12)
    }
    val countViews = ArrayList<Pair<Int, TextView>>(BUTTON_PAGE_MAX)
    val tabsTrack = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(scope.dp(4), scope.dp(4), scope.dp(4), scope.dp(4))
        background = scope.roundedSurface(theme.trackColor, 11)
    }

    fun styleTabs() {
        val pageCount = prefs.buttonPageCount
        val activeEdit = getEditingPage().coerceIn(0, pageCount - 1)
        tabsTrack.visibility = if (pageCount > 1) View.VISIBLE else View.GONE
        tabsTrack.removeAllViews()
        if (pageCount <= 1) return
        for (p in 0 until pageCount) {
            val selected = p == activeEdit
            val tv = TextView(ctx).apply {
                tag = "btn_edit_page_$p"
                text = scope.getString(R.string.button_page_tab_fmt, p + 1)
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                typeface = if (selected) scope.sansMedium else Typeface.DEFAULT
                setTextColor(if (selected) theme.accentColor else theme.secondaryTextColor)
                background = if (selected) {
                    scope.roundedSurface(theme.elevatedColor, 8).apply { setStroke(maxOf(1, scope.dp(1)), theme.accentColor) }
                } else {
                    scope.ripple(null, theme.rippleColor, 8)
                }
                elevation = if (selected) scope.dp(1).toFloat() else 0f
                isClickable = true
                setOnClickListener {
                    scope.haptic(this)
                    if (getEditingPage() != p) {
                        setEditingPage(p)
                        styleTabs()
                        onEditingPageChanged(p)
                    }
                }
            }
            tabsTrack.addView(tv, LinearLayout.LayoutParams(0, scope.dp(34), 1f).apply {
                setMargins(scope.dp(2), 0, scope.dp(2), 0)
            })
        }
    }

    fun renderPageSelector() {
        val pageCount = prefs.buttonPageCount
        countViews.forEach { (n, tv) ->
            val selected = pageCount == n
            tv.typeface = if (selected) scope.sansMedium else Typeface.DEFAULT
            tv.setTextColor(if (selected) theme.textColor else theme.secondaryTextColor)
            tv.background = if (selected) {
                scope.roundedSurface(theme.elevatedColor, 9).apply { setStroke(maxOf(1, scope.dp(1)), theme.borderColor) }
            } else {
                scope.ripple(null, theme.rippleColor, 9)
            }
            tv.elevation = if (selected) scope.dp(1).toFloat() else 0f
        }
        styleTabs()
    }
    bindRefresh(::renderPageSelector)

    for (n in BUTTON_PAGE_MIN..BUTTON_PAGE_MAX) {
        val tv = TextView(ctx).apply {
            tag = "btn_page_count_$n"
            text = resources.getQuantityString(R.plurals.button_page_count, n, n)
            textSize = 13.5f
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                scope.haptic(this)
                if (prefs.buttonPageCount != n) {
                    prefs.applyButtonPageCount(n)
                    renderPageSelector()
                    scope.reloadService()
                    onPageCountChanged(n)
                }
            }
        }
        countViews.add(n to tv)
        countTrack.addView(tv, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply {
            setMargins(scope.dp(2), 0, scope.dp(2), 0)
        })
    }
    renderPageSelector()

    col.addView(countTrack)
    col.addView(tabsTrack, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = scope.dp(8)
    })
    return col
}

internal data class ButtonMapGeometry(
    val totalH: Int,
    val padRect: ControlRect,
    val slotRects: List<ControlRect>,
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

private fun applyFrameRect(v: View, r: ControlRect) {
    val lp = (v.layoutParams as? FrameLayout.LayoutParams) ?: FrameLayout.LayoutParams(r.w, r.h)
    lp.width = r.w
    lp.height = r.h
    lp.leftMargin = r.x
    lp.topMargin = r.y
    v.layoutParams = lp
}

private fun safeSlotIconPadding(scope: SettingsUiScope, rect: ControlRect, cell: Int): Pair<Int, Int> {
    val minDim = minOf(rect.w, rect.h).coerceAtLeast(1)
    val standardIconPx = (cell * 0.54f).roundToInt()
    val safeMargin = minOf(scope.dp(4), (minDim / 4).coerceAtLeast(1))
    val maxIconPx = (minDim - safeMargin).coerceAtLeast(1)
    val minIconPx = minOf(scope.dp(6), maxIconPx)
    val iconPx = minOf(standardIconPx, maxIconPx).coerceAtLeast(minIconPx)
    val padHoriz = ((rect.w - iconPx) / 2).coerceAtLeast(0)
    val padVert = ((rect.h - iconPx) / 2).coerceAtLeast(0)
    return padHoriz to padVert
}

private fun edgeNameRes(edge: CustomEdge): Int = when (edge) {
    CustomEdge.TOP -> R.string.custom_edge_top
    CustomEdge.BOTTOM -> R.string.custom_edge_bottom
    CustomEdge.LEFT -> R.string.custom_edge_left
    CustomEdge.RIGHT -> R.string.custom_edge_right
}

private fun cornerNameRes(corner: CustomCorner): Int = when (corner) {
    CustomCorner.TOP_LEFT -> R.string.custom_corner_tl
    CustomCorner.TOP_RIGHT -> R.string.custom_corner_tr
    CustomCorner.BOTTOM_LEFT -> R.string.custom_corner_bl
    CustomCorner.BOTTOM_RIGHT -> R.string.custom_corner_br
}

private class CustomSelectionBarRefs(
    val bar: LinearLayout,
    val titleTv: TextView,
    val cornerBtnRow: LinearLayout,
    val narrowBtn: TextView,
    val widenBtn: TextView,
    val equalizeBtn: TextView,
)

/**
 * 按钮槽位编辑：画一张和真实面板同布局的自适应缩略图，
 * 中间是触控板；预设模式单击直接换动作，自定义模式支持选中微调 / 再点换动作 / 拖动同边或跨角手柄。
 */
internal fun buttonSlotMap(
    scope: SettingsUiScope,
    host: ButtonSlotEditorHost,
    page: Int,
    selectedCustomSlot: Int?,
    onSelectCustomSlot: (Int?) -> Unit,
    onGeometryMutated: () -> Unit,
    onSlotActionChanged: () -> Unit,
): View {
    val ctx = scope.context
    val prefs = scope.prefs
    val theme = scope.theme
    val isCustom = prefs.customLayoutEnabled
    val pageCount = prefs.buttonPageCount
    val activeEditPage = page.coerceIn(0, pageCount - 1)
    var liveCfg = prefs.customLayoutForPage(activeEditPage).normalized()
    val count = if (isCustom) liveCfg.totalSlots else prefs.buttonCount
    val pageButtons = prefs.buttonPages().getOrElse(activeEditPage) { emptyList() }
    val slots = pageButtons.take(count).toMutableList()
    while (slots.size < count) slots.add(PadAction.NONE)
    val pressFeedbackEnabled = { prefs.pressFeedback }

    val gap = scope.dp(6)
    val available = ctx.resources.displayMetrics.widthPixels - scope.dp(16) * 4
    val cell = ((available - 5 * gap) / 6).coerceAtMost(scope.dp(50))
    val span = 4 * cell + 3 * gap
    val totalW = 6 * cell + 5 * gap
    val map = FrameLayout(ctx)

    fun place(v: View, x: Int, y: Int, w: Int, h: Int) {
        map.addView(v, FrameLayout.LayoutParams(w, h).apply {
            leftMargin = x
            topMargin = y
        })
    }

    val initialGeom = computeInitialButtonMapLayout(isCustom, liveCfg, count, cell, gap, span, totalW, slots)
    var currentTotalH = initialGeom.totalH
    var currentPadRect = initialGeom.padRect
    val slotRectsMut = initialGeom.slotRects.toMutableList()

    // 中间触控板底衬与提示
    val padBgView = View(ctx).apply {
        background = scope.borderedSurface(theme.trackColor, theme.borderColor, 16)
    }
    place(padBgView, currentPadRect.x, currentPadRect.y, currentPadRect.w, currentPadRect.h)

    val padHintView = TextView(ctx).apply {
        text = scope.getString(R.string.btn_edit_buttons)
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(theme.secondaryTextColor)
        setPadding(scope.dp(8), 0, scope.dp(8), scope.dp(if (pageCount > 1) 10 else 0))
    }
    place(padHintView, currentPadRect.x, currentPadRect.y, currentPadRect.w, currentPadRect.h)

    var dotBarView: LinearLayout? = null
    if (pageCount > 1) {
        val dotBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val dotH = scope.dp(4)
        for (p in 0 until pageCount) {
            val active = p == activeEditPage
            val dotW = if (active) scope.dp(12) else dotH
            val dot = View(ctx).apply {
                background = scope.roundedSurface(if (active) theme.accentColor else theme.tertiaryTextColor, 999)
                alpha = if (active) 0.9f else 0.45f
            }
            dotBar.addView(dot, LinearLayout.LayoutParams(dotW, dotH).apply {
                if (p > 0) marginStart = scope.dp(4)
            })
        }
        dotBarView = dotBar
        place(dotBar, currentPadRect.x, currentPadRect.y + currentPadRect.h - scope.dp(12), currentPadRect.w, scope.dp(8))
        if (currentPadRect.w < scope.dp(36) || currentPadRect.h < scope.dp(28)) {
            dotBar.visibility = View.GONE
        }
    }

    var activeSelection: Int? = selectedCustomSlot?.takeIf { isCustom && it in slots.indices }
    val slotViews = ArrayList<ImageView>(slotRectsMut.size)
    val slotFaces = ArrayList<GradientDrawable>(slotRectsMut.size)
    val slotMasks = ArrayList<GradientDrawable>(slotRectsMut.size)

    fun describeSlot(index: Int): String = if (isCustom) {
        slotPositionDescription(index, liveCfg, ctx)
    } else {
        slotPositionDescription(index, count, ctx)
    }

    fun styleSlotView(index: Int) {
        val iv = slotViews.getOrNull(index) ?: return
        val face = slotFaces.getOrNull(index) ?: return
        val action = slots.getOrElse(index) { PadAction.NONE }
        val selected = isCustom && activeSelection == index
        val empty = action == PadAction.NONE
        val grip = PadAction.isGrip(action)
        iv.setImageResource(action.iconRes)
        iv.imageTintList = when {
            selected && empty -> scope.colors.accent
            empty -> scope.colors.tertiaryText
            grip -> scope.colors.accent
            else -> scope.colors.text
        }
        when {
            selected -> {
                face.setColor(if (empty || grip) theme.accentSoftColor else theme.elevatedColor)
                face.setStroke(maxOf(2, scope.dp(2)), theme.accentColor)
            }
            empty -> {
                val minDim = slotRectsMut.getOrNull(index)?.let { minOf(it.w, it.h) } ?: cell
                val dash = minOf(scope.dp(3).toFloat(), (minDim * 0.3f).coerceAtLeast(scope.dp(1).toFloat()))
                face.setColor(Color.TRANSPARENT)
                face.setStroke(maxOf(1, scope.dp(1) / 2), theme.tertiaryTextColor, dash, dash)
            }
            grip -> {
                face.setColor(theme.accentSoftColor)
                face.setStroke(maxOf(1, scope.dp(1)), theme.accentSoftStrongColor)
            }
            else -> {
                face.setColor(theme.elevatedColor)
                face.setStroke(maxOf(1, scope.dp(1) / 2), theme.borderColor)
            }
        }
        iv.elevation = if (selected || (!empty && !grip)) scope.dp(1).toFloat() else 0f
        iv.contentDescription = "${describeSlot(index)}: ${scope.getString(action.labelRes)}"
        iv.invalidate()
    }

    fun refreshSlotGeometry(index: Int, rect: ControlRect) {
        val iv = slotViews.getOrNull(index) ?: return
        val face = slotFaces.getOrNull(index) ?: return
        val mask = slotMasks.getOrNull(index) ?: return
        val radius = minOf(rect.w, rect.h) / 2f
        val (padHoriz, padVert) = safeSlotIconPadding(scope, rect, cell)
        face.cornerRadius = radius
        mask.cornerRadius = radius
        iv.setPadding(padHoriz, padVert, padHoriz, padVert)
        applyFrameRect(iv, rect)
        if (slots.getOrElse(index) { PadAction.NONE } == PadAction.NONE) {
            styleSlotView(index)
        } else {
            face.invalidateSelf()
        }
    }

    fun edgeTotalSpan(edge: CustomEdge, cfg: CustomLayoutConfig): Int {
        val (start, end) = customEdgeRange(edge, cfg, 0, totalW, 0, currentTotalH, cell, gap)
        return (end - start).coerceAtLeast(0)
    }

    fun edgeMinSizes(edge: CustomEdge, cfg: CustomLayoutConfig): List<Int> {
        val start = cfg.edgeStart(edge)
        val cnt = cfg.countOf(edge)
        val edgeActions = List(cnt) { i -> slots.getOrElse(start + i) { PadAction.NONE } }
        return customEdgeMinSizes(cell, cnt, edgeActions)
    }

    var selectionBarRefs: CustomSelectionBarRefs? = null
    var applyFullCustomGeometry: (CustomLayoutConfig) -> Unit = {}

    fun updateSelectionBar() {
        val refs = selectionBarRefs ?: return
        val slot = activeSelection
        if (!isCustom || slot == null || slot !in slots.indices) {
            refs.bar.visibility = View.GONE
            return
        }
        val (edge, innerIdx) = liveCfg.locate(slot) ?: run {
            refs.bar.visibility = View.GONE
            return
        }
        refs.bar.visibility = View.VISIBLE
        val action = slots[slot]
        val actionTitle = scope.getString(action.labelRes)
        refs.titleTv.text = scope.getString(R.string.custom_selected_slot_fmt, describeSlot(slot), actionTitle)

        val cRow = refs.cornerBtnRow
        cRow.removeAllViews()
        val adjCorners = adjacentCornersForSlot(liveCfg, edge, innerIdx)
        if (adjCorners.isEmpty()) {
            cRow.visibility = View.GONE
        } else {
            cRow.visibility = View.VISIBLE
            val desiredOwner = if (edge.isHorizontal) CornerOwner.HORIZONTAL else CornerOwner.VERTICAL
            val yieldOwner = if (edge.isHorizontal) CornerOwner.VERTICAL else CornerOwner.HORIZONTAL
            adjCorners.forEachIndexed { idx, corner ->
                val owned = liveCfg.cornerOf(corner) == desiredOwner
                val cornerName = scope.getString(cornerNameRes(corner))
                val label = scope.getString(
                    if (owned) R.string.custom_corner_release_fmt else R.string.custom_corner_claim_fmt,
                    cornerName,
                )
                val pill = TextView(ctx).apply {
                    text = label
                    textSize = 12.5f
                    typeface = scope.sansMedium
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setTextColor(if (owned) theme.accentColor else theme.textColor)
                    background = scope.ripple(
                        if (owned) {
                            scope.borderedSurface(theme.accentSoftColor, theme.accentColor, 10)
                        } else {
                            scope.borderedSurface(theme.elevatedColor, theme.borderColor, 10)
                        },
                        theme.rippleColor,
                        10,
                    )
                    isClickable = true
                    setOnClickListener {
                        scope.haptic(it)
                        val nextOwner = if (owned) yieldOwner else desiredOwner
                        val nextCfg = liveCfg.withCorner(corner, nextOwner)
                        if (nextCfg != liveCfg) {
                            applyFullCustomGeometry(nextCfg)
                            updateSelectionBar()
                            onGeometryMutated()
                        }
                    }
                }
                cRow.addView(pill, LinearLayout.LayoutParams(0, scope.dp(34), 1f).apply {
                    if (idx > 0) marginStart = scope.dp(6)
                })
            }
        }

        val spanPx = edgeTotalSpan(edge, liveCfg)
        val mins = edgeMinSizes(edge, liveCfg)
        val multiOnEdge = liveCfg.countOf(edge) >= 2
        val canWiden = canWidenSlot(liveCfg, edge, innerIdx, spanPx, gap, cell, mins)
        val canNarrow = canNarrowSlot(liveCfg, edge, innerIdx, spanPx, gap, mins)
        refs.narrowBtn.apply {
            isEnabled = canNarrow
            isClickable = canNarrow
            alpha = if (canNarrow) 1f else 0.38f
        }
        refs.widenBtn.apply {
            isEnabled = canWiden
            isClickable = canWiden
            alpha = if (canWiden) 1f else 0.38f
        }
        refs.equalizeBtn.apply {
            isEnabled = multiOnEdge
            isClickable = multiOnEdge
            alpha = if (multiOnEdge) 1f else 0.38f
        }
    }

    var relayoutCurrentSlotsOnly: () -> Unit = {}

    slotRectsMut.forEachIndexed { index, rect ->
        val radius = minOf(rect.w, rect.h) / 2f
        val (padHoriz, padVert) = safeSlotIconPadding(scope, rect, cell)

        val face = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
        }
        val mask = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.WHITE)
        }
        val iv = ImageView(ctx).apply {
            tag = "btn_slot_$index"
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(padHoriz, padVert, padHoriz, padVert)
            background = RippleDrawable(scope.colors.ripple, face, mask)
            isClickable = true
            PressFeedback.attach(this, maxTiltX = 5.5f, maxTiltY = 6f, pressScale = 0.93f, sinkDp = 1.5f, isEnabled = pressFeedbackEnabled)
            setOnClickListener {
                scope.haptic(this)
                if (isCustom && activeSelection != index) {
                    val prev = activeSelection
                    activeSelection = index
                    onSelectCustomSlot(index)
                    if (prev != null) styleSlotView(prev)
                    styleSlotView(index)
                    updateSelectionBar()
                } else {
                    pickButtonSlotAction(scope, host, activeEditPage, index, slots[index]) { picked ->
                        slots[index] = picked
                        relayoutCurrentSlotsOnly()
                        styleSlotView(index)
                        updateSelectionBar()
                        onSlotActionChanged()
                    }
                }
            }
        }
        slotViews.add(iv)
        slotFaces.add(face)
        slotMasks.add(mask)
        styleSlotView(index)
        place(iv, rect.x, rect.y, rect.w, rect.h)
    }

    var repositionEdgeDividersFn: (CustomEdge) -> Unit = {}
    var repositionCornerHandlesFn: () -> Unit = {}

    relayoutCurrentSlotsOnly = {
        if (isCustom) {
            val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
            for (slot in slots.indices) {
                val rect = newLayout.slots.getOrNull(slot) ?: continue
                slotRectsMut[slot] = rect
                refreshSlotGeometry(slot, rect)
            }
            CustomEdge.ALL.forEach { repositionEdgeDividersFn(it) }
        }
    }

    fun applyUpdatedEdgeGeometry(edge: CustomEdge, updatedCfg: CustomLayoutConfig) {
        liveCfg = updatedCfg
        val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
        val start = liveCfg.edgeStart(edge)
        val cnt = liveCfg.countOf(edge)
        for (i in 0 until cnt) {
            val slot = start + i
            val rect = newLayout.slots.getOrNull(slot) ?: continue
            slotRectsMut[slot] = rect
            refreshSlotGeometry(slot, rect)
        }
        repositionEdgeDividersFn(edge)
        scope.touchpad()?.previewDivider(activeEditPage, liveCfg)
    }

    fun saveGeometry() {
        // A template's implicit actions depend on its weights. Freeze the current actions before changing them.
        val actions = prefs.buttonPages().getOrNull(activeEditPage) ?: return
        prefs.setCustomLayoutForPage(activeEditPage, liveCfg, mapOf(activeEditPage to actions))
        host.updatePanelGeometry()
    }

    applyFullCustomGeometry = { updatedCfg ->
        liveCfg = updatedCfg.normalized()
        val newTotalH = computeCustomMapHeight(liveCfg, cell, gap)
        if (newTotalH != currentTotalH) {
            currentTotalH = newTotalH
            (map.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.height != currentTotalH) {
                    lp.height = currentTotalH
                    map.layoutParams = lp
                }
            }
        }
        val newLayout = layoutCustomRects(liveCfg, cell, gap, 0, totalW, 0, currentTotalH, slots)
        currentPadRect = newLayout.pad
        applyFrameRect(padBgView, currentPadRect)
        applyFrameRect(padHintView, currentPadRect)
        dotBarView?.let { bar ->
            if (currentPadRect.w >= scope.dp(36) && currentPadRect.h >= scope.dp(28)) {
                bar.visibility = View.VISIBLE
                applyFrameRect(bar, ControlRect(currentPadRect.x, currentPadRect.y + currentPadRect.h - scope.dp(12), currentPadRect.w, scope.dp(8)))
            } else {
                bar.visibility = View.GONE
            }
        }
        for (slot in slots.indices) {
            val rect = newLayout.slots.getOrNull(slot) ?: continue
            slotRectsMut[slot] = rect
            refreshSlotGeometry(slot, rect)
        }
        CustomEdge.ALL.forEach { repositionEdgeDividersFn(it) }
        repositionCornerHandlesFn()
        saveGeometry()
    }

    if (isCustom) {
        repositionEdgeDividersFn = attachEdgeDividerHandles(
            scope = scope,
            map = map,
            gap = gap,
            slotRectsMut = slotRectsMut,
            getLiveCfg = { liveCfg },
            edgeTotalSpan = ::edgeTotalSpan,
            edgeMinSizes = ::edgeMinSizes,
            onEdgeGeometryUpdated = ::applyUpdatedEdgeGeometry,
            onDragFinished = { original ->
                if (prefs.customLayoutEnabled && activeEditPage < prefs.buttonPageCount &&
                    prefs.customLayoutForPage(activeEditPage) == original && liveCfg != original
                ) {
                    saveGeometry()
                    updateSelectionBar()
                    onGeometryMutated()
                } else {
                    host.updatePanelGeometry()
                }
            },
        )
        repositionCornerHandlesFn = attachCornerSeamHandles(
            scope = scope,
            map = map,
            cell = cell,
            gap = gap,
            totalW = totalW,
            getCurrentTotalH = { currentTotalH },
            getLiveCfg = { liveCfg },
            onApplyFullGeometry = { nextCfg ->
                applyFullCustomGeometry(nextCfg)
                updateSelectionBar()
                onGeometryMutated()
            },
        )
    }

    val wrapper = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, scope.dp(16), 0, scope.dp(8))
    }
    wrapper.addView(map, LinearLayout.LayoutParams(totalW, currentTotalH).apply {
        gravity = Gravity.CENTER_HORIZONTAL
    })

    if (isCustom) {
        val refs = buildCustomSelectionBar(
            scope = scope,
            getActiveSelection = { activeSelection },
            onChangeAction = { slot ->
                pickButtonSlotAction(scope, host, activeEditPage, slot, slots[slot]) { picked ->
                    slots[slot] = picked
                    relayoutCurrentSlotsOnly()
                    styleSlotView(slot)
                    updateSelectionBar()
                    onSlotActionChanged()
                }
            },
            onNarrow = { slot ->
                val (edge, innerIdx) = liveCfg.locate(slot) ?: return@buildCustomSelectionBar
                val nextCfg = smartNarrowSlot(
                    cfg = liveCfg,
                    edge = edge,
                    innerIdx = innerIdx,
                    edgeSpan = edgeTotalSpan(edge, liveCfg),
                    gap = gap,
                    edgeMinSizes = edgeMinSizes(edge, liveCfg),
                )
                if (nextCfg != liveCfg) {
                    applyFullCustomGeometry(nextCfg)
                    updateSelectionBar()
                    onGeometryMutated()
                }
            },
            onWiden = { slot ->
                val (edge, innerIdx) = liveCfg.locate(slot) ?: return@buildCustomSelectionBar
                val nextCfg = smartWidenSlot(
                    cfg = liveCfg,
                    edge = edge,
                    innerIdx = innerIdx,
                    edgeSpan = edgeTotalSpan(edge, liveCfg),
                    gap = gap,
                    buttonSize = cell,
                    edgeMinSizes = edgeMinSizes(edge, liveCfg),
                )
                if (nextCfg != liveCfg) {
                    applyFullCustomGeometry(nextCfg)
                    updateSelectionBar()
                    onGeometryMutated()
                }
            },
            onEqualize = { slot ->
                val (edge, _) = liveCfg.locate(slot) ?: return@buildCustomSelectionBar
                val nextCfg = liveCfg.withWeights(edge, equalizeEdgeWeights(liveCfg.countOf(edge)))
                if (nextCfg != liveCfg) {
                    applyFullCustomGeometry(nextCfg)
                    updateSelectionBar()
                    onGeometryMutated()
                }
            },
        )
        selectionBarRefs = refs
        updateSelectionBar()

        wrapper.addView(refs.bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(scope.dp(16), scope.dp(12), scope.dp(16), 0)
        })
        wrapper.addView(hintText(scope, scope.getString(R.string.custom_slot_map_hint)).apply {
            setPadding(scope.dp(16), scope.dp(8), scope.dp(16), 0)
        })
    }

    return wrapper
}

/** 同边胶囊间拖拽调宽手柄（仅自定义模式）。 */
private fun attachEdgeDividerHandles(
    scope: SettingsUiScope,
    map: FrameLayout,
    gap: Int,
    slotRectsMut: List<ControlRect>,
    getLiveCfg: () -> CustomLayoutConfig,
    edgeTotalSpan: (CustomEdge, CustomLayoutConfig) -> Int,
    edgeMinSizes: (CustomEdge, CustomLayoutConfig) -> List<Int>,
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
        val start = getLiveCfg().edgeStart(edge)
        for ((handleBox, _, divIdx) in list) {
            val a = slotRectsMut.getOrNull(start + divIdx) ?: continue
            val b = slotRectsMut.getOrNull(start + divIdx + 1) ?: continue
            if (edge.isHorizontal) {
                val cx = (a.x + a.w + b.x) / 2
                val hw = minOf(scope.dp(20), gap + scope.dp(14))
                val hh = maxOf(scope.dp(24), a.h - scope.dp(4))
                applyFrameRect(handleBox, ControlRect(cx - hw / 2, a.y + (a.h - hh) / 2, hw, hh))
            } else {
                val cy = (a.y + a.h + b.y) / 2
                val hw = maxOf(scope.dp(24), a.w - scope.dp(4))
                val hh = minOf(scope.dp(20), gap + scope.dp(14))
                applyFrameRect(handleBox, ControlRect(a.x + (a.w - hw) / 2, cy - hh / 2, hw, hh))
            }
        }
    }

    CustomEdge.ALL.forEach { edge ->
        val cnt = getLiveCfg().countOf(edge)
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
                val cfg = getLiveCfg()
                val before = cfg.edgeStart(edge) + divIdx
                contentDescription = scope.getString(
                    R.string.custom_divider_drag_desc,
                    slotPositionDescription(before, cfg, ctx),
                    slotPositionDescription(before + 1, cfg, ctx),
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                addView(grip, gripLp)
            }
            box.setAccessibilityDelegate(object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.isScrollable = true
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    val step = when (action) {
                        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -8
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 8
                        else -> return super.performAccessibilityAction(host, action, args)
                    }
                    if (activeDrag != null || !host.isEnabled) return false
                    val cfg = getLiveCfg()
                    val weights = dragEdgeDivider(
                        cfg.weightsOf(edge), divIdx, scope.dp(step).toFloat(),
                        edgeTotalSpan(edge, cfg), gap, edgeMinSizes(edge, cfg),
                    )
                    val next = cfg.withWeights(edge, weights)
                    if (next == cfg) return false
                    onEdgeGeometryUpdated(edge, next)
                    onDragFinished(cfg)
                    scope.haptic(host)
                    return true
                }
            })
            var startRaw = 0f
            var drag: DividerDrag? = null
            box.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (activeDrag != null) return@setOnTouchListener false
                        startRaw = if (edge.isHorizontal) ev.rawX else ev.rawY
                        val startCfg = getLiveCfg()
                        val startWeights = startCfg.weightsOf(edge)
                        val spanPx = edgeTotalSpan(edge, startCfg)
                        val minSizes = edgeMinSizes(edge, startCfg)
                        drag = DividerDrag(frames, preview = { delta ->
                            val weights = dragEdgeDivider(startWeights, divIdx, delta, spanPx, gap, minSizes)
                            val next = startCfg.withWeights(edge, weights)
                            if (next != getLiveCfg()) onEdgeGeometryUpdated(edge, next)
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
private fun attachCornerSeamHandles(
    scope: SettingsUiScope,
    map: FrameLayout,
    cell: Int,
    gap: Int,
    totalW: Int,
    getCurrentTotalH: () -> Int,
    getLiveCfg: () -> CustomLayoutConfig,
    onApplyFullGeometry: (CustomLayoutConfig) -> Unit,
): () -> Unit {
    val ctx = scope.context
    val theme = scope.theme
    val cornerHandles = HashMap<CustomCorner, Pair<FrameLayout, View>>(4)
    var draggingCorner: CustomCorner? = null

    fun styleCornerHandle(corner: CustomCorner, dragging: Boolean) {
        val (_, grip) = cornerHandles[corner] ?: return
        val owner = getLiveCfg().cornerOf(corner)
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
        val boxSize = maxOf(scope.dp(26), (cell * 0.64f).roundToInt())
        val currentTotalH = getCurrentTotalH()
        for ((corner, pair) in cornerHandles) {
            val (box, grip) = pair
            val owner = getLiveCfg().cornerOf(corner)
            val ownerRes = when (owner) {
                CornerOwner.HORIZONTAL -> edgeNameRes(corner.horizontalEdge)
                CornerOwner.VERTICAL -> edgeNameRes(corner.verticalEdge)
                CornerOwner.OPEN -> R.string.custom_corner_open
            }
            box.contentDescription = scope.getString(
                R.string.custom_corner_seam_desc, scope.getString(cornerNameRes(corner)), scope.getString(ownerRes),
            )
            val cx: Int
            val cy: Int
            val gw: Int
            val gh: Int
            when (owner) {
                CornerOwner.HORIZONTAL -> {
                    cx = if (corner.horizontalOutSign < 0) cell / 2 else totalW - cell / 2
                    cy = if (corner.verticalOutSign < 0) cell + gap / 2 else currentTotalH - cell - gap / 2
                    gw = scope.dp(14)
                    gh = scope.dp(3)
                }
                CornerOwner.VERTICAL -> {
                    cx = if (corner.horizontalOutSign < 0) cell + gap / 2 else totalW - cell - gap / 2
                    cy = if (corner.verticalOutSign < 0) cell / 2 else currentTotalH - cell / 2
                    gw = scope.dp(3)
                    gh = scope.dp(14)
                }
                CornerOwner.OPEN -> {
                    cx = if (corner.horizontalOutSign < 0) cell / 2 else totalW - cell / 2
                    cy = if (corner.verticalOutSign < 0) cell / 2 else currentTotalH - cell / 2
                    gw = scope.dp(9)
                    gh = scope.dp(9)
                }
            }
            applyFrameRect(box, ControlRect(cx - boxSize / 2, cy - boxSize / 2, boxSize, boxSize))
            val gLp = (grip.layoutParams as? FrameLayout.LayoutParams)
                ?: FrameLayout.LayoutParams(gw, gh, Gravity.CENTER)
            if (gLp.width != gw || gLp.height != gh) {
                gLp.width = gw
                gLp.height = gh
                gLp.gravity = Gravity.CENTER
                grip.layoutParams = gLp
            }
            styleCornerHandle(corner, draggingCorner == corner)
        }
    }

    val touchSlop = ViewConfiguration.get(ctx).scaledTouchSlop.toFloat()
    val dragThreshold = cell * 0.3f
    CustomCorner.entries.forEach { corner ->
        val cfg = getLiveCfg()
        val hCnt = cfg.countOf(corner.horizontalEdge)
        val vCnt = cfg.countOf(corner.verticalEdge)
        if (hCnt <= 0 || vCnt <= 0) return@forEach
        val grip = View(ctx)
        val box = FrameLayout(ctx).apply {
            isFocusable = true
            setOnClickListener {
                val live = getLiveCfg()
                onApplyFullGeometry(live.withCorner(corner, nextCornerOwnerCycle(live.cornerOf(corner))))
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
                    val live = getLiveCfg()
                    val curOwner = live.cornerOf(corner)
                    val nextOwner = resolveCornerDragOwner(corner, curOwner, dx, dy, dragThreshold)
                    if (nextOwner != curOwner) {
                        dragged = true
                        startRawX = ev.rawX
                        startRawY = ev.rawY
                        onApplyFullGeometry(live.withCorner(corner, nextOwner))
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

/** 自定义模式选中槽位无障碍精调栏。 */
private fun buildCustomSelectionBar(
    scope: SettingsUiScope,
    getActiveSelection: () -> Int?,
    onChangeAction: (Int) -> Unit,
    onNarrow: (Int) -> Unit,
    onWiden: (Int) -> Unit,
    onEqualize: (Int) -> Unit,
): CustomSelectionBarRefs {
    val ctx = scope.context
    val theme = scope.theme
    val bar = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(scope.dp(12), scope.dp(10), scope.dp(12), scope.dp(10))
        background = scope.borderedSurface(theme.trackColor, theme.borderColor, 14)
    }
    val topRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val titleTv = TextView(ctx).apply {
        textSize = 13.5f
        typeface = scope.sansMedium
        setTextColor(theme.textColor)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val actionBtn = TextView(ctx).apply {
        text = scope.getString(R.string.custom_btn_change_action)
        textSize = 12.5f
        typeface = scope.sansMedium
        setTextColor(theme.onAccentColor)
        setPadding(scope.dp(12), scope.dp(6), scope.dp(12), scope.dp(6))
        background = scope.ripple(scope.roundedSurface(theme.accentColor, 999), 0x33FAF9F5, 999)
        isClickable = true
        setOnClickListener {
            scope.haptic(it)
            val slot = getActiveSelection() ?: return@setOnClickListener
            onChangeAction(slot)
        }
    }
    topRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
        marginEnd = scope.dp(8)
    })
    topRow.addView(actionBtn)
    bar.addView(topRow)

    val cornerRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        visibility = View.GONE
    }
    bar.addView(cornerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = scope.dp(8)
    })

    fun fineBtn(label: String, onTap: (Int) -> Unit): TextView = TextView(ctx).apply {
        text = label
        textSize = 12.5f
        typeface = scope.sansMedium
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(theme.textColor)
        background = scope.ripple(scope.borderedSurface(theme.elevatedColor, theme.borderColor, 10), theme.rippleColor, 10)
        isClickable = true
        setOnClickListener {
            scope.haptic(it)
            val slot = getActiveSelection() ?: return@setOnClickListener
            onTap(slot)
        }
    }

    val narrow = fineBtn(scope.getString(R.string.custom_btn_narrow), onNarrow)
    val widen = fineBtn(scope.getString(R.string.custom_btn_widen), onWiden)
    val equalize = fineBtn(scope.getString(R.string.custom_btn_equalize), onEqualize)

    val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    btnRow.addView(narrow, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply { marginEnd = scope.dp(6) })
    btnRow.addView(widen, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply { marginEnd = scope.dp(6) })
    btnRow.addView(equalize, LinearLayout.LayoutParams(0, scope.dp(36), 1f))
    bar.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
        topMargin = scope.dp(8)
    })

    return CustomSelectionBarRefs(
        bar = bar,
        titleTv = titleTv,
        cornerBtnRow = cornerRow,
        narrowBtn = narrow,
        widenBtn = widen,
        equalizeBtn = equalize,
    )
}

private fun pickButtonSlotAction(
    scope: SettingsUiScope,
    host: ButtonSlotEditorHost,
    page: Int,
    index: Int,
    current: PadAction,
    onUpdated: (PadAction) -> Unit,
) {
    val prefs = scope.prefs
    scope.showTrackedDialog(
        ActionPicker.build(
            scope.context,
            scope.isDark,
            current,
            actions = PadAction.TOUCHPAD_ACTIONS,
            accentColor = scope.theme.accentColor,
        ) { picked ->
            val pageCount = prefs.buttonPageCount
            val targetPage = page.coerceIn(0, pageCount - 1)
            val updated = replacePageSlot(prefs.buttonPages(), targetPage, index, picked, prefs.panelPositionLocked)
            if (updated == null) {
                scope.toast(scope.getString(if (pageCount > 1) R.string.need_move_key_pages else R.string.need_move_key))
                return@build
            }
            prefs.setButtonPage(targetPage, updated[targetPage])
            scope.reloadService()
            if (targetPage > 0) host.previewButtonPage(targetPage, animate = false)
            onUpdated(picked)
        },
    )
}
