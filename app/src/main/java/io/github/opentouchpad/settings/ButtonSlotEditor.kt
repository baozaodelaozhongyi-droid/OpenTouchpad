package io.github.opentouchpad.settings

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.ActionPicker
import io.github.opentouchpad.BUTTON_PAGE_MAX
import io.github.opentouchpad.BUTTON_PAGE_MIN
import io.github.opentouchpad.ButtonLayoutMode
import io.github.opentouchpad.CUSTOM_EDGE_MAX_COUNT
import io.github.opentouchpad.CUSTOM_TEMPLATE_BALANCED
import io.github.opentouchpad.CUSTOM_TEMPLATE_BOTTOM_BAR
import io.github.opentouchpad.CUSTOM_TEMPLATE_RIGHT_L
import io.github.opentouchpad.ControlRect
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.CustomLayoutTemplate
import io.github.opentouchpad.PadAction
import io.github.opentouchpad.Prefs
import io.github.opentouchpad.PressFeedback
import io.github.opentouchpad.R
import io.github.opentouchpad.iconRes
import io.github.opentouchpad.labelRes
import io.github.opentouchpad.replacePageSlot
import io.github.opentouchpad.templateMatching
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

    fun commitMutation(page: Int, result: CustomPageMutationResult) {
        if (result.repaired) {
            scope.toast(scope.getString(R.string.button_page_repaired_toast))
        }
        prefs.setCustomLayoutForPage(page, result.config, result.changedPages)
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
        val result = computeHorizontalMirrorMutation(
            oldConfig = prefs.customLayoutForPage(page),
            page = page,
            pageButtons = prefs.allStoredButtonPages()[page],
        )
        commitMutation(page, result)
    }.apply { tag = "custom_btn_mirror" }

    tplMeta.forEach { (tpl, labelRes) ->
        val tv = makeActionChip(scope.getString(labelRes)) {
            val page = currentEditPage()
            val result = computeTemplateApplication(
                template = tpl,
                page = page,
                pageCount = prefs.buttonPageCount,
                allPages = prefs.allStoredButtonPages(),
                positionLocked = prefs.panelPositionLocked,
            )
            commitMutation(page, result)
        }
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
        val page = currentEditPage()
        when (
            val outcome = computeEdgeCountMutation(
                oldConfig = prefs.customLayoutForPage(page),
                edge = edge,
                targetCount = target,
                page = page,
                pageCount = prefs.buttonPageCount,
                allPages = prefs.allStoredButtonPages(),
                positionLocked = prefs.panelPositionLocked,
            )
        ) {
            EdgeCountMutationResult.Unchanged -> Unit
            EdgeCountMutationResult.NeedAtLeastOneSlot ->
                scope.toast(scope.getString(R.string.custom_edge_need_one_toast))
            is EdgeCountMutationResult.Updated -> commitMutation(page, outcome.mutation)
        }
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
    val initialCfg = prefs.customLayoutForPage(activeEditPage).normalized()
    val count = if (isCustom) initialCfg.totalSlots else prefs.buttonCount
    val pageButtons = prefs.buttonPages().getOrElse(activeEditPage) { emptyList() }

    val gap = scope.dp(6)
    val available = ctx.resources.displayMetrics.widthPixels - scope.dp(16) * 4
    val cell = ((available - 5 * gap) / 6).coerceAtMost(scope.dp(50))
    val span = 4 * cell + 3 * gap
    val totalW = 6 * cell + 5 * gap

    val state = ButtonSlotMapState(
        isCustom = isCustom,
        activeEditPage = activeEditPage,
        initialConfig = initialCfg,
        count = count,
        cell = cell,
        gap = gap,
        span = span,
        totalW = totalW,
        initialSlots = pageButtons,
        initialSelection = selectedCustomSlot,
    )
    val pressFeedbackEnabled = { prefs.pressFeedback }
    val map = FrameLayout(ctx)

    fun place(v: View, r: ControlRect) {
        map.addView(v, FrameLayout.LayoutParams(r.w, r.h).apply {
            leftMargin = r.x
            topMargin = r.y
        })
    }

    val padBgView = View(ctx).apply {
        background = scope.borderedSurface(theme.trackColor, theme.borderColor, 16)
    }
    place(padBgView, state.currentPadRect)

    val padHintView = TextView(ctx).apply {
        text = scope.getString(R.string.btn_edit_buttons)
        textSize = 12f
        gravity = Gravity.CENTER
        setTextColor(theme.secondaryTextColor)
        setPadding(scope.dp(8), 0, scope.dp(8), scope.dp(if (pageCount > 1) 10 else 0))
    }
    place(padHintView, state.currentPadRect)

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
        val pad = state.currentPadRect
        place(dotBar, ControlRect(pad.x, pad.y + pad.h - scope.dp(12), pad.w, scope.dp(8)))
        if (pad.w < scope.dp(36) || pad.h < scope.dp(28)) {
            dotBar.visibility = View.GONE
        }
    }

    val slotViews = ArrayList<ImageView>(state.slotRects.size)
    val slotFaces = ArrayList<GradientDrawable>(state.slotRects.size)
    val slotMasks = ArrayList<GradientDrawable>(state.slotRects.size)
    var selectionBar: CustomSelectionBarController? = null
    var repositionEdgeDividers: (CustomEdge) -> Unit = {}
    var repositionCornerHandles: () -> Unit = {}

    fun styleSlotView(index: Int) {
        val iv = slotViews.getOrNull(index) ?: return
        val face = slotFaces.getOrNull(index) ?: return
        val action = state.slots.getOrElse(index) { PadAction.NONE }
        val selected = state.isCustom && state.activeSelection == index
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
                val minDim = state.slotRects.getOrNull(index)?.let { minOf(it.w, it.h) } ?: cell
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
        iv.contentDescription = "${describeButtonSlot(index, state, ctx)}: ${scope.getString(action.labelRes)}"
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
        if (state.slots.getOrElse(index) { PadAction.NONE } == PadAction.NONE) {
            styleSlotView(index)
        } else {
            face.invalidateSelf()
        }
    }

    fun saveGeometry() {
        // A template's implicit actions depend on its weights. Freeze the current actions before changing them.
        val actions = prefs.buttonPages().getOrNull(activeEditPage) ?: return
        prefs.setCustomLayoutForPage(activeEditPage, state.liveCfg, mapOf(activeEditPage to actions))
        host.updatePanelGeometry()
    }

    fun applyEdgePreview(edge: CustomEdge, updatedCfg: CustomLayoutConfig) {
        val affected = state.applyEdgePreviewConfig(edge, updatedCfg)
        for (slot in affected) {
            state.slotRects.getOrNull(slot)?.let { refreshSlotGeometry(slot, it) }
        }
        repositionEdgeDividers(edge)
        scope.touchpad()?.previewDivider(activeEditPage, state.liveCfg)
    }

    fun applyFullCustomGeometry(updatedCfg: CustomLayoutConfig) {
        if (state.applyFullCustomConfig(updatedCfg)) {
            (map.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.height != state.currentTotalH) {
                    lp.height = state.currentTotalH
                    map.layoutParams = lp
                }
            }
        }
        val pad = state.currentPadRect
        applyFrameRect(padBgView, pad)
        applyFrameRect(padHintView, pad)
        dotBarView?.let { bar ->
            if (pad.w >= scope.dp(36) && pad.h >= scope.dp(28)) {
                bar.visibility = View.VISIBLE
                applyFrameRect(bar, ControlRect(pad.x, pad.y + pad.h - scope.dp(12), pad.w, scope.dp(8)))
            } else {
                bar.visibility = View.GONE
            }
        }
        for (slot in state.slots.indices) {
            state.slotRects.getOrNull(slot)?.let { refreshSlotGeometry(slot, it) }
        }
        CustomEdge.ALL.forEach { repositionEdgeDividers(it) }
        repositionCornerHandles()
        saveGeometry()
    }

    fun editSlotAction(slotIndex: Int) {
        pickButtonSlotAction(scope, host, activeEditPage, slotIndex, state.slots[slotIndex]) { picked ->
            state.updateSlotAction(slotIndex, picked)
            if (state.isCustom) {
                for (slot in state.slots.indices) {
                    state.slotRects.getOrNull(slot)?.let { refreshSlotGeometry(slot, it) }
                }
                CustomEdge.ALL.forEach { repositionEdgeDividers(it) }
            }
            styleSlotView(slotIndex)
            selectionBar?.update()
            onSlotActionChanged()
        }
    }

    state.slotRects.forEachIndexed { index, rect ->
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
                val (selectedChanged, prev) = state.trySelectSlot(index)
                if (selectedChanged) {
                    onSelectCustomSlot(index)
                    if (prev != null) styleSlotView(prev)
                    styleSlotView(index)
                    selectionBar?.update()
                } else {
                    editSlotAction(index)
                }
            }
        }
        slotViews.add(iv)
        slotFaces.add(face)
        slotMasks.add(mask)
        styleSlotView(index)
        place(iv, rect)
    }

    if (isCustom) {
        repositionEdgeDividers = attachEdgeDividerHandles(
            scope = scope,
            map = map,
            state = state,
            onEdgeGeometryUpdated = ::applyEdgePreview,
            onDragFinished = { original ->
                if (prefs.customLayoutEnabled && activeEditPage < prefs.buttonPageCount &&
                    prefs.customLayoutForPage(activeEditPage) == original && state.liveCfg != original
                ) {
                    saveGeometry()
                    selectionBar?.update()
                    onGeometryMutated()
                } else {
                    host.updatePanelGeometry()
                }
            },
        )
        repositionCornerHandles = attachCornerSeamHandles(
            scope = scope,
            map = map,
            state = state,
            onApplyFullGeometry = { nextCfg ->
                applyFullCustomGeometry(nextCfg)
                selectionBar?.update()
                onGeometryMutated()
            },
        )
    }

    val wrapper = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, scope.dp(16), 0, scope.dp(8))
    }
    wrapper.addView(map, LinearLayout.LayoutParams(totalW, state.currentTotalH).apply {
        gravity = Gravity.CENTER_HORIZONTAL
    })

    if (isCustom) {
        val barController = CustomSelectionBarController(
            scope = scope,
            state = state,
            onChangeAction = ::editSlotAction,
            onApplyConfig = { nextCfg ->
                applyFullCustomGeometry(nextCfg)
                selectionBar?.update()
                onGeometryMutated()
            },
        )
        selectionBar = barController
        barController.update()

        wrapper.addView(barController.bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(scope.dp(16), scope.dp(12), scope.dp(16), 0)
        })
        wrapper.addView(hintText(scope, scope.getString(R.string.custom_slot_map_hint)).apply {
            setPadding(scope.dp(16), scope.dp(8), scope.dp(16), 0)
        })
    }

    return wrapper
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
