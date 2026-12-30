package io.github.opentouchpad.settings

import android.content.Context
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.TextView
import io.github.opentouchpad.CornerOwner
import io.github.opentouchpad.CustomCorner
import io.github.opentouchpad.CustomEdge
import io.github.opentouchpad.CustomLayoutConfig
import io.github.opentouchpad.R
import io.github.opentouchpad.labelRes
import io.github.opentouchpad.slotPositionDescription

internal fun edgeNameRes(edge: CustomEdge): Int = when (edge) {
    CustomEdge.TOP -> R.string.custom_edge_top
    CustomEdge.BOTTOM -> R.string.custom_edge_bottom
    CustomEdge.LEFT -> R.string.custom_edge_left
    CustomEdge.RIGHT -> R.string.custom_edge_right
}

internal fun cornerNameRes(corner: CustomCorner): Int = when (corner) {
    CustomCorner.TOP_LEFT -> R.string.custom_corner_tl
    CustomCorner.TOP_RIGHT -> R.string.custom_corner_tr
    CustomCorner.BOTTOM_LEFT -> R.string.custom_corner_bl
    CustomCorner.BOTTOM_RIGHT -> R.string.custom_corner_br
}

internal fun describeButtonSlot(index: Int, state: ButtonSlotMapState, context: Context): String =
    if (state.isCustom) {
        slotPositionDescription(index, state.liveCfg, context)
    } else {
        slotPositionDescription(index, state.count, context)
    }

internal fun edgeDividerContentDescription(
    edge: CustomEdge,
    divIdx: Int,
    cfg: CustomLayoutConfig,
    context: Context,
): String {
    val before = cfg.edgeStart(edge) + divIdx
    return context.getString(
        R.string.custom_divider_drag_desc,
        slotPositionDescription(before, cfg, context),
        slotPositionDescription(before + 1, cfg, context),
    )
}

internal fun cornerSeamContentDescription(
    corner: CustomCorner,
    owner: CornerOwner,
    context: Context,
): String {
    val ownerRes = when (owner) {
        CornerOwner.HORIZONTAL -> edgeNameRes(corner.horizontalEdge)
        CornerOwner.VERTICAL -> edgeNameRes(corner.verticalEdge)
        CornerOwner.OPEN -> R.string.custom_corner_open
    }
    return context.getString(
        R.string.custom_corner_seam_desc,
        context.getString(cornerNameRes(corner)),
        context.getString(ownerRes),
    )
}

/**
 * Accessibility delegate allowing TalkBack / switch-access users to adjust custom edge dividers
 * via `ACTION_SCROLL_BACKWARD` / `ACTION_SCROLL_FORWARD` without touch dragging.
 */
internal fun createEdgeDividerAccessibilityDelegate(
    scope: SettingsUiScope,
    state: ButtonSlotMapState,
    edge: CustomEdge,
    divIdx: Int,
    isDragActive: () -> Boolean,
    onEdgeGeometryUpdated: (CustomEdge, CustomLayoutConfig) -> Unit,
    onDragFinished: (CustomLayoutConfig) -> Unit,
): View.AccessibilityDelegate = object : View.AccessibilityDelegate() {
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
        if (isDragActive() || !host.isEnabled) return false
        val original = state.liveCfg
        val next = state.computeDividerStepConfig(edge, divIdx, scope.dp(step).toFloat()) ?: return false
        onEdgeGeometryUpdated(edge, next)
        onDragFinished(original)
        scope.haptic(host)
        return true
    }
}

/**
 * 自定义模式选中槽位无障碍精调栏控制器：提供不依赖手势拖拽的换动作、角落归属切换与加宽/变窄/均分操作。
 */
internal class CustomSelectionBarController(
    private val scope: SettingsUiScope,
    private val state: ButtonSlotMapState,
    private val onChangeAction: (Int) -> Unit,
    private val onApplyConfig: (CustomLayoutConfig) -> Unit,
) {
    val bar: LinearLayout
    private val titleTv: TextView
    private val cornerBtnRow: LinearLayout
    private val narrowBtn: TextView
    private val widenBtn: TextView
    private val equalizeBtn: TextView

    init {
        val ctx = scope.context
        val theme = scope.theme
        bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(scope.dp(12), scope.dp(10), scope.dp(12), scope.dp(10))
            background = scope.borderedSurface(theme.trackColor, theme.borderColor, 14)
        }
        val topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleTv = TextView(ctx).apply {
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
                val slot = state.activeSelection ?: return@setOnClickListener
                onChangeAction(slot)
            }
        }
        topRow.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = scope.dp(8)
        })
        topRow.addView(actionBtn)
        bar.addView(topRow)

        cornerBtnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        bar.addView(cornerBtnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = scope.dp(8)
        })

        fun fineBtn(label: String, computeNext: (Int) -> CustomLayoutConfig?): TextView = TextView(ctx).apply {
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
                val slot = state.activeSelection ?: return@setOnClickListener
                computeNext(slot)?.let(onApplyConfig)
            }
        }

        narrowBtn = fineBtn(scope.getString(R.string.custom_btn_narrow), state::computeNarrowedConfig)
        widenBtn = fineBtn(scope.getString(R.string.custom_btn_widen), state::computeWidenedConfig)
        equalizeBtn = fineBtn(scope.getString(R.string.custom_btn_equalize), state::computeEqualizedConfig)

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(narrowBtn, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply { marginEnd = scope.dp(6) })
        btnRow.addView(widenBtn, LinearLayout.LayoutParams(0, scope.dp(36), 1f).apply { marginEnd = scope.dp(6) })
        btnRow.addView(equalizeBtn, LinearLayout.LayoutParams(0, scope.dp(36), 1f))
        bar.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = scope.dp(8)
        })
    }

    fun update() {
        val ui = state.selectionUiState()
        if (ui == null) {
            bar.visibility = View.GONE
            return
        }
        val ctx = scope.context
        val theme = scope.theme
        bar.visibility = View.VISIBLE
        val actionTitle = scope.getString(ui.action.labelRes)
        titleTv.text = scope.getString(
            R.string.custom_selected_slot_fmt,
            describeButtonSlot(ui.slot, state, ctx),
            actionTitle,
        )

        cornerBtnRow.removeAllViews()
        if (ui.adjacentCornerOwnership.isEmpty()) {
            cornerBtnRow.visibility = View.GONE
        } else {
            cornerBtnRow.visibility = View.VISIBLE
            ui.adjacentCornerOwnership.forEachIndexed { idx, (corner, owned) ->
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
                        state.toggleCornerOwnership(ui.edge, corner, owned)?.let(onApplyConfig)
                    }
                }
                cornerBtnRow.addView(pill, LinearLayout.LayoutParams(0, scope.dp(34), 1f).apply {
                    if (idx > 0) marginStart = scope.dp(6)
                })
            }
        }

        narrowBtn.apply {
            isEnabled = ui.canNarrow
            isClickable = ui.canNarrow
            alpha = if (ui.canNarrow) 1f else 0.38f
        }
        widenBtn.apply {
            isEnabled = ui.canWiden
            isClickable = ui.canWiden
            alpha = if (ui.canWiden) 1f else 0.38f
        }
        equalizeBtn.apply {
            isEnabled = ui.canEqualize
            isClickable = ui.canEqualize
            alpha = if (ui.canEqualize) 1f else 0.38f
        }
    }
}
